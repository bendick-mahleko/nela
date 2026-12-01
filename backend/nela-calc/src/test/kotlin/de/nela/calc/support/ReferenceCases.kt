package de.nela.calc.support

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
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate

/**
 * A reference case (Software Design §10): input plus the expected statements, as JSON in
 * src/test/resources/reference-cases. Only the expected fields that are present are compared;
 * statement lines are compared as a whole set, so an extra or missing line fails.
 */
data class ReferenceCase(
    val id: String,
    val title: String,
    /** "2026", "2027" (the released rule sets) or "test" (TestRules, for periods without a rule set yet). */
    val rules: String,
    val input: PeriodInput,
    val expected: JsonNode,
)

object ReferenceCases {
    private val json = JsonMapper.builder().build()
    val directory: Path = Path.of("src/test/resources/reference-cases")

    fun all(): List<ReferenceCase> =
        Files
            .list(directory)
            .use { files -> files.filter { it.toString().endsWith(".json") }.sorted().toList() }
            .map(::load)

    fun load(file: Path): ReferenceCase {
        val root = json.readTree(file.toFile())
        return ReferenceCase(
            root.text("id"),
            root.text("title"),
            root.optText("rules") ?: "test",
            input(root.path("input")),
            root.path("expected"),
        )
    }

    fun input(node: JsonNode): PeriodInput {
        val period = node.path("period")
        return PeriodInput(
            property =
                Property(
                    totalLivingArea = node.path("property").decimal("totalLivingArea"),
                    energySource = node.path("property").optText("energySource"),
                    heatingInstalledOn = node.path("property").optText("heatingInstalledOn")?.let(LocalDate::parse),
                ),
            units = node.path("units").items().map(::unit),
            tenancies = node.path("tenancies").items().map(::tenancy),
            costs = node.path("costs").items().map(::cost),
            heating = node.path("heating").takeIf { !it.isMissingNode && !it.isNull }?.let(::heating),
            co2 =
                node
                    .path(
                        "co2",
                    ).takeIf { !it.isMissingNode && !it.isNull }
                    ?.let { Co2Input(it.decimal("co2Cost"), it.decimal("emissionsKg")) },
            period = DateRange(LocalDate.parse(period[0].asString()), LocalDate.parse(period[1].asString())),
            suggestion =
                node.path("suggestion").takeIf { !it.isMissingNode }?.let {
                    SuggestionOptions(it.decimal("surchargePercent"), it.decimal("roundTo"))
                } ?: SuggestionOptions(),
            meters = node.path("meters").items().map(::meter),
            heatingCostSplit = node.path("heatingCostSplit").takeIf { !it.isMissingNode && !it.isNull }?.let(::heatingCostSplit),
        )
    }

    private fun meter(n: JsonNode) =
        Meter(
            id = MeterId(n.text("id")),
            unitId = n.optText("unit")?.let(::UnitId),
            type = MeterType.valueOf(n.text("type")),
            label = n.text("label"),
            readings = n.path("readings").items().map { MeterReading(LocalDate.parse(it[0].asString()), BigDecimal(it[1].asString())) },
        )

    private fun heatingCostSplit(n: JsonNode) =
        HeatingCostSplit(
            heatingByConsumptionPercent = n.decimal("heating"),
            hotWaterByConsumptionPercent = n.decimal("hotWater"),
            heatingMeterType = n.optText("heatingMeterType")?.let(MeterType::valueOf) ?: MeterType.HEAT,
            hotWaterMethod = n.optText("hotWaterMethod")?.let(HotWaterMethod::valueOf),
            hotWaterTemperature = n.optDecimal("hotWaterTemperature"),
            fuelQuantity = n.optDecimal("fuelQuantity"),
            fuelUnit = n.optText("fuelUnit")?.let(FuelUnit::valueOf),
        )

    private fun unit(n: JsonNode) =
        RentalUnit(
            id = UnitId(n.text("id")),
            name = n.text("name"),
            livingArea = n.decimal("livingArea"),
            occupants = n.path("occupants").asInt(1),
            ownershipShare = n.optDecimal("ownershipShare"),
            customKeys = n.path("customKeys").properties().associate { (k, v) -> k to BigDecimal(v.asString()) },
        )

    private fun tenancy(n: JsonNode): Tenancy {
        val notAgreed =
            n
                .path("notAgreed")
                .items()
                .map { CostCategory.valueOf(it.asString()) }
                .toSet()
        return Tenancy(
            id = TenancyId(n.text("id")),
            unitId = UnitId(n.text("unit")),
            tenantNames = n.path("tenants").items().map { it.asString() },
            start = LocalDate.parse(n.text("start")),
            end = n.optText("end")?.let(LocalDate::parse),
            occupants = n.path("occupants").takeIf { it.isNumber }?.asInt(),
            prepayments =
                n.path("prepayments").items().map {
                    Prepayment(LocalDate.parse(it.text("from")), it.decimal("operating"), it.optDecimal("heating") ?: BigDecimal.ZERO)
                },
            agreedCategories = if (notAgreed.isEmpty()) null else CostCategory.entries.toSet() - notAgreed,
        )
    }

    private fun cost(n: JsonNode): Cost {
        val amount = n.decimal("amount")
        return Cost(
            id = CostId(n.text("id")),
            category = CostCategory.valueOf(n.text("category")),
            description = n.text("description"),
            amount = amount,
            passableAmount = n.optDecimal("passable") ?: amount,
            labourAmount = n.optDecimal("labour") ?: BigDecimal.ZERO,
            labourType = n.optText("labourType")?.let(LabourType::valueOf),
            billedFrom = n.optText("billedFrom")?.let(LocalDate::parse),
            billedTo = n.optText("billedTo")?.let(LocalDate::parse),
            key = n.path("key").takeIf { !it.isMissingNode && !it.isNull }?.let(::key),
        )
    }

    private fun key(n: JsonNode): AllocationKey =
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

            "CONSUMPTION" -> {
                AllocationKey.Consumption(
                    n.path("values").properties().associate { (k, v) ->
                        val consumer =
                            if (k.startsWith(
                                    "vacancy:",
                                )
                            ) {
                                Consumer.OfVacancy(UnitId(k.removePrefix("vacancy:")))
                            } else {
                                Consumer.OfTenancy(TenancyId(k))
                            }
                        consumer to BigDecimal(v.asString())
                    },
                )
            }

            "METER" -> {
                AllocationKey.Meters(MeterType.valueOf(n.text("meterType")))
            }

            else -> {
                error("Unknown key type $type")
            }
        }

    private fun heating(n: JsonNode) =
        HeatingInput(
            results =
                n.path("results").items().map {
                    HeatingResult(
                        unitId = UnitId(it.text("unit")),
                        tenancyId = it.optText("tenancy")?.let(::TenancyId),
                        heating = it.decimal("heating"),
                        hotWater = it.optDecimal("hotWater") ?: BigDecimal.ZERO,
                    )
                },
            provider = n.optText("provider"),
        )

    private fun JsonNode.items(): List<JsonNode> = (0 until size()).map { get(it) }

    private fun JsonNode.text(field: String): String = path(field).asString()

    private fun JsonNode.optText(field: String): String? = path(field).takeIf { !it.isMissingNode && !it.isNull }?.asString()

    private fun JsonNode.decimal(field: String): BigDecimal = BigDecimal(text(field))

    private fun JsonNode.optDecimal(field: String): BigDecimal? = optText(field)?.let(::BigDecimal)
}
