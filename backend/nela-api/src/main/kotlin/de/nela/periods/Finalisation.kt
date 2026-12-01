package de.nela.periods

import de.nela.calc.model.AllocationKey
import de.nela.calc.model.Co2Input
import de.nela.calc.model.Consumer
import de.nela.calc.model.Cost
import de.nela.calc.model.CostCategory
import de.nela.calc.model.CostId
import de.nela.calc.model.FuelUnit
import de.nela.calc.model.HeatingCostSplit
import de.nela.calc.model.HeatingInput
import de.nela.calc.model.HeatingResult
import de.nela.calc.model.HotWaterMethod
import de.nela.calc.model.LabourType
import de.nela.calc.model.Meter
import de.nela.calc.model.MeterId
import de.nela.calc.model.MeterReading
import de.nela.calc.model.MeterType
import de.nela.calc.model.PeriodInput
import de.nela.calc.model.Prepayment
import de.nela.calc.model.Property
import de.nela.calc.model.RentalUnit
import de.nela.calc.model.SuggestionOptions
import de.nela.calc.model.Tenancy
import de.nela.calc.model.TenancyId
import de.nela.calc.model.UnitId
import de.nela.calc.time.DateRange
import de.nela.contract.model.Calculation
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import de.nela.properties.PropertyDirectory
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

data class PostalAddress(
    val street: String,
    val postalCode: String,
    val city: String,
)

/** Who receives a tenant's statement: names, correspondence address and email at the time of finalising. */
data class Recipient(
    val tenancyId: UUID,
    val names: List<String>,
    val address: String?,
    val email: String?,
)

/** Everything the statements module freezes when a period is finalised (design decision N5). */
data class FinalisationData(
    val period: PeriodRow,
    val property: PostalAddress,
    val draft: DraftCalculation,
    /** The result as the landlord reviewed it: names, formulas, warnings. */
    val view: Calculation,
    val recipients: List<Recipient>,
    /** The engine input as JSON ([PeriodInputJson]), for recalculation years later. */
    val inputJson: String,
)

/**
 * Published interface for the statements module (Stage 7). The period's state belongs to this module;
 * statements asks it to freeze the period, mark it sent, or reopen it for a correction.
 */
interface PeriodFinalisation {
    /** Recalculates the draft and collects what a statement version stores. Only for drafts. */
    fun prepare(periodId: UUID): FinalisationData

    /** DRAFT → FINAL; costs, heating and settings are locked from now on. */
    fun markFinal(periodId: UUID)

    /** The period's current state. */
    fun state(periodId: UUID): PeriodState

    /** FINAL → SENT on the first delivery; no change otherwise. */
    fun markSent(periodId: UUID)

    /** FINAL or SENT → DRAFT, to prepare a corrected version (NF-06). */
    fun reopen(periodId: UUID): PeriodRow

    /** Recalculates a stored input with the recorded rule set (N5); returns the result's text hash. */
    fun recalculatedResultHash(
        inputJson: String,
        ruleSetVersion: String,
    ): String
}

@Service
@Profile(RuntimeInstance.PROFILE_API)
class PeriodFinalisationService(
    private val periods: PeriodsService,
    private val repository: PeriodRepository,
    private val calculation: CalculationService,
    private val properties: PropertyDirectory,
    private val costs: de.nela.costs.CostInputs,
) : PeriodFinalisation {
    override fun prepare(periodId: UUID): FinalisationData {
        val period = periods.editable(periodId)
        if (costs.openDrafts(periodId) > 0) {
            throw NelaException("COST_DRAFTS_OPEN", HttpStatus.CONFLICT, "Check or delete the costs suggested from last year first.")
        }
        val draft = calculation.calculate(periodId)
        val property = properties.findProperty(period.propertyId) ?: throw notFound("PROPERTY")
        val recipients =
            draft.context.tenancies.map {
                Recipient(it.id, it.data.tenantNames, it.data.correspondenceAddress, it.data.email)
            }
        return FinalisationData(
            period = period,
            property = PostalAddress(property.data.street, property.data.postalCode, property.data.city),
            draft = draft,
            view = CalculationView.api(draft),
            recipients = recipients,
            inputJson = PeriodInputJson.write(draft.input),
        )
    }

    override fun markFinal(periodId: UUID) {
        if (!repository.setState(periodId, from = setOf(PeriodState.DRAFT), to = PeriodState.FINAL)) notDraft()
    }

    override fun state(periodId: UUID): PeriodState = periods.get(periodId).state

    override fun markSent(periodId: UUID) {
        repository.setState(periodId, from = setOf(PeriodState.FINAL), to = PeriodState.SENT)
    }

    override fun reopen(periodId: UUID): PeriodRow {
        periods.get(periodId)
        if (!repository.setState(periodId, from = setOf(PeriodState.FINAL, PeriodState.SENT), to = PeriodState.DRAFT)) {
            throw NelaException("PERIOD_NOT_FINAL", HttpStatus.CONFLICT, "Only a finalised statement can be corrected.")
        }
        return periods.get(periodId)
    }

    override fun recalculatedResultHash(
        inputJson: String,
        ruleSetVersion: String,
    ): String = Recalculation.resultHash(inputJson, ruleSetVersion)

    private fun notDraft(): Nothing = throw NelaException("PERIOD_NOT_DRAFT", HttpStatus.CONFLICT, "This statement is already finalised.")
}

/**
 * N5: a stored input recalculated with its recorded rule set; pure, so the worker can use it too. The
 * result is compared under the engine version recorded with the statement: a newer engine must give
 * the same result, and only its version label may differ (Stage 13, ADR 0016).
 */
object Recalculation {
    fun resultHash(
        inputJson: String,
        ruleSetVersion: String,
        engineVersion: String = de.nela.calc.NelaCalc.ENGINE_VERSION,
    ): String {
        val input = PeriodInputJson.read(inputJson)
        val result =
            de.nela.calc.StatementEngine
                .create()
                .calculate(
                    input,
                    de.nela.calc.rules.NelaRuleSets.all
                        .byVersion(ruleSetVersion),
                )
        return CalculationService.sha256(result.copy(engineVersion = engineVersion).toString())
    }
}

/**
 * The engine input as JSON and back, without loss: decimals as strings, dates as ISO text, keys and
 * consumers spelled out. Stored with every statement version so it can be recalculated (N5).
 */
object PeriodInputJson {
    private val json = JsonMapper.builder().build()

    fun write(input: PeriodInput): String {
        val root = json.createObjectNode()
        root.putObject("property").apply {
            put("totalLivingArea", input.property.totalLivingArea.toPlainString())
            input.property.heatingType?.let { put("heatingType", it) }
            input.property.energySource?.let { put("energySource", it) }
            input.property.heatingInstalledOn?.let { put("heatingInstalledOn", it.toString()) }
        }
        root.putArray("units").apply {
            input.units.forEach { u ->
                addObject().apply {
                    put("id", u.id.value)
                    put("name", u.name)
                    put("livingArea", u.livingArea.toPlainString())
                    put("occupants", u.occupants)
                    u.ownershipShare?.let { put("ownershipShare", it.toPlainString()) }
                    putObject("customKeys").apply { u.customKeys.forEach { (k, v) -> put(k, v.toPlainString()) } }
                }
            }
        }
        root.putArray("tenancies").apply {
            input.tenancies.forEach { t ->
                addObject().apply {
                    put("id", t.id.value)
                    put("unitId", t.unitId.value)
                    putArray("tenantNames").apply { t.tenantNames.forEach { add(it) } }
                    put("start", t.start.toString())
                    t.end?.let { put("end", it.toString()) }
                    t.occupants?.let { put("occupants", it) }
                    putArray("prepayments").apply {
                        t.prepayments.forEach { p ->
                            addObject().apply {
                                put("validFrom", p.validFrom.toString())
                                put("operatingCosts", p.operatingCosts.toPlainString())
                                put("heating", p.heating.toPlainString())
                            }
                        }
                    }
                    t.agreedCategories?.let { cats ->
                        putArray("agreedCategories").apply { cats.map { it.name }.sorted().forEach { add(it) } }
                    }
                }
            }
        }
        root.putArray("costs").apply {
            input.costs.forEach { c ->
                addObject().apply {
                    put("id", c.id.value)
                    put("category", c.category.name)
                    put("description", c.description)
                    put("amount", c.amount.toPlainString())
                    put("passableAmount", c.passableAmount.toPlainString())
                    put("labourAmount", c.labourAmount.toPlainString())
                    c.labourType?.let { put("labourType", it.name) }
                    c.billedFrom?.let { put("billedFrom", it.toString()) }
                    c.billedTo?.let { put("billedTo", it.toString()) }
                    c.key?.let { writeKey(putObject("key"), it) }
                }
            }
        }
        input.heating?.let { h ->
            root.putObject("heating").apply {
                h.provider?.let { put("provider", it) }
                putArray("results").apply {
                    h.results.forEach { r ->
                        addObject().apply {
                            put("unitId", r.unitId.value)
                            r.tenancyId?.let { put("tenancyId", it.value) }
                            put("heating", r.heating.toPlainString())
                            put("hotWater", r.hotWater.toPlainString())
                        }
                    }
                }
            }
        }
        input.co2?.let {
            root
                .putObject(
                    "co2",
                ).put("co2Cost", it.co2Cost.toPlainString())
                .put("emissionsKg", it.emissionsKg.toPlainString())
        }
        root.putArray("period").add(input.period.start.toString()).add(input.period.endInclusive.toString())
        root
            .putObject("suggestion")
            .put("surchargePercent", input.suggestion.surchargePercent.toPlainString())
            .put("roundTo", input.suggestion.roundTo.toPlainString())
        // Release 1.1 (PT-05, CA-05): only written when used, so older inputs keep their exact text.
        if (input.meters.isNotEmpty()) {
            root.putArray("meters").apply {
                input.meters.forEach { m ->
                    addObject().apply {
                        put("id", m.id.value)
                        m.unitId?.let { put("unitId", it.value) }
                        put("type", m.type.name)
                        put("label", m.label)
                        putArray("readings").apply {
                            m.readings.forEach { r -> addObject().put("date", r.date.toString()).put("value", r.value.toPlainString()) }
                        }
                    }
                }
            }
        }
        input.heatingCostSplit?.let { s ->
            root.putObject("heatingCostSplit").apply {
                put("heatingByConsumptionPercent", s.heatingByConsumptionPercent.toPlainString())
                put("hotWaterByConsumptionPercent", s.hotWaterByConsumptionPercent.toPlainString())
                put("heatingMeterType", s.heatingMeterType.name)
                s.hotWaterMethod?.let { put("hotWaterMethod", it.name) }
                s.hotWaterTemperature?.let { put("hotWaterTemperature", it.toPlainString()) }
                s.fuelQuantity?.let { put("fuelQuantity", it.toPlainString()) }
                s.fuelUnit?.let { put("fuelUnit", it.name) }
            }
        }
        return json.writeValueAsString(root)
    }

    private fun writeKey(
        node: ObjectNode,
        key: AllocationKey,
    ) {
        node.put("type", key.type.name)
        when (key) {
            is AllocationKey.Custom -> {
                node.put("name", key.name)
            }

            is AllocationKey.Meters -> {
                node.put("meterType", key.meterType.name)
            }

            is AllocationKey.Consumption -> {
                node.put("unitLabel", key.unitLabel)
                val values = node.putObject("values")
                key.values.entries
                    .sortedBy { consumer(it.key) }
                    .forEach { (c, v) -> values.put(consumer(c), v.toPlainString()) }
            }

            else -> {
                Unit
            }
        }
    }

    private fun consumer(c: Consumer): String =
        when (c) {
            is Consumer.OfTenancy -> c.tenancyId.value
            is Consumer.OfVacancy -> "vacancy:${c.unitId.value}"
        }

    fun read(text: String): PeriodInput {
        val root = json.readTree(text)
        val p = root.path("property")
        return PeriodInput(
            property =
                Property(
                    totalLivingArea = p.decimal("totalLivingArea"),
                    heatingType = p.opt("heatingType"),
                    energySource = p.opt("energySource"),
                    heatingInstalledOn = p.opt("heatingInstalledOn")?.let(LocalDate::parse),
                ),
            units =
                root.path("units").items().map { u ->
                    RentalUnit(
                        id = UnitId(u.text("id")),
                        name = u.text("name"),
                        livingArea = u.decimal("livingArea"),
                        occupants = u.path("occupants").asInt(),
                        ownershipShare = u.opt("ownershipShare")?.let(::BigDecimal),
                        customKeys =
                            u
                                .path("customKeys")
                                .properties()
                                .associate { (k, v) -> k to BigDecimal(v.asString()) }
                                .toSortedMap(),
                    )
                },
            tenancies =
                root.path("tenancies").items().map { t ->
                    Tenancy(
                        id = TenancyId(t.text("id")),
                        unitId = UnitId(t.text("unitId")),
                        tenantNames = t.path("tenantNames").items().map { it.asString() },
                        start = LocalDate.parse(t.text("start")),
                        end = t.opt("end")?.let(LocalDate::parse),
                        occupants = t.path("occupants").takeIf { it.isNumber }?.asInt(),
                        prepayments =
                            t.path("prepayments").items().map {
                                Prepayment(LocalDate.parse(it.text("validFrom")), it.decimal("operatingCosts"), it.decimal("heating"))
                            },
                        agreedCategories =
                            t
                                .path("agreedCategories")
                                .takeIf { it.isArray }
                                ?.items()
                                ?.map { CostCategory.valueOf(it.asString()) }
                                ?.toSortedSet(),
                    )
                },
            costs =
                root.path("costs").items().map { c ->
                    Cost(
                        id = CostId(c.text("id")),
                        category = CostCategory.valueOf(c.text("category")),
                        description = c.text("description"),
                        amount = c.decimal("amount"),
                        passableAmount = c.decimal("passableAmount"),
                        labourAmount = c.decimal("labourAmount"),
                        labourType = c.opt("labourType")?.let(LabourType::valueOf),
                        billedFrom = c.opt("billedFrom")?.let(LocalDate::parse),
                        billedTo = c.opt("billedTo")?.let(LocalDate::parse),
                        key = c.path("key").takeIf { it.isObject }?.let(::readKey),
                    )
                },
            heating =
                root.path("heating").takeIf { it.isObject }?.let { h ->
                    HeatingInput(
                        results =
                            h.path("results").items().map {
                                HeatingResult(
                                    UnitId(it.text("unitId")),
                                    it.opt("tenancyId")?.let(::TenancyId),
                                    it.decimal("heating"),
                                    it.decimal("hotWater"),
                                )
                            },
                        provider = h.opt("provider"),
                    )
                },
            co2 = root.path("co2").takeIf { it.isObject }?.let { Co2Input(it.decimal("co2Cost"), it.decimal("emissionsKg")) },
            period = DateRange(LocalDate.parse(root.path("period")[0].asString()), LocalDate.parse(root.path("period")[1].asString())),
            suggestion = root.path("suggestion").let { SuggestionOptions(it.decimal("surchargePercent"), it.decimal("roundTo")) },
            meters =
                root.path("meters").items().map { m ->
                    Meter(
                        id = MeterId(m.text("id")),
                        unitId = m.opt("unitId")?.let(::UnitId),
                        type = MeterType.valueOf(m.text("type")),
                        label = m.text("label"),
                        readings = m.path("readings").items().map { MeterReading(LocalDate.parse(it.text("date")), it.decimal("value")) },
                    )
                },
            heatingCostSplit =
                root.path("heatingCostSplit").takeIf { it.isObject }?.let { s ->
                    HeatingCostSplit(
                        heatingByConsumptionPercent = s.decimal("heatingByConsumptionPercent"),
                        hotWaterByConsumptionPercent = s.decimal("hotWaterByConsumptionPercent"),
                        heatingMeterType = MeterType.valueOf(s.text("heatingMeterType")),
                        hotWaterMethod = s.opt("hotWaterMethod")?.let(HotWaterMethod::valueOf),
                        hotWaterTemperature = s.opt("hotWaterTemperature")?.let(::BigDecimal),
                        fuelQuantity = s.opt("fuelQuantity")?.let(::BigDecimal),
                        fuelUnit = s.opt("fuelUnit")?.let(FuelUnit::valueOf),
                    )
                },
        )
    }

    private fun readKey(n: JsonNode): AllocationKey =
        when (val type = n.text("type")) {
            "LIVING_AREA" -> {
                AllocationKey.LivingArea
            }

            "OCCUPANTS" -> {
                AllocationKey.Occupants
            }

            "UNITS" -> {
                AllocationKey.Units
            }

            "OWNERSHIP_SHARE" -> {
                AllocationKey.OwnershipShare
            }

            "CUSTOM" -> {
                AllocationKey.Custom(n.text("name"))
            }

            "METER" -> {
                AllocationKey.Meters(MeterType.valueOf(n.text("meterType")))
            }

            "CONSUMPTION" -> {
                AllocationKey.Consumption(
                    n.path("values").properties().associate { (k, v) ->
                        val c =
                            if (k.startsWith(
                                    "vacancy:",
                                )
                            ) {
                                Consumer.OfVacancy(UnitId(k.removePrefix("vacancy:")))
                            } else {
                                Consumer.OfTenancy(TenancyId(k))
                            }
                        c to BigDecimal(v.asString())
                    },
                    n.opt("unitLabel") ?: "Verbrauchseinheiten",
                )
            }

            else -> {
                error("Unknown key type $type")
            }
        }

    private fun JsonNode.items(): List<JsonNode> = (0 until size()).map { get(it) }

    private fun JsonNode.text(field: String): String = path(field).asString()

    private fun JsonNode.opt(field: String): String? = path(field).takeIf { !it.isMissingNode && !it.isNull }?.asString()

    private fun JsonNode.decimal(field: String): BigDecimal = BigDecimal(path(field).asString())
}
