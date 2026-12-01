package de.nela.calc.rules

import de.nela.calc.model.CostCategory
import de.nela.calc.model.KeyType
import de.nela.calc.model.MeterType
import de.nela.calc.money.Fraction
import java.math.BigDecimal

/**
 * Defaults shared by rule sets: German labels and warning texts, and the parameters that haven't
 * changed so far. Stage 3 moves the texts into versioned data files next to the legal tables.
 */
public abstract class AbstractRuleSet : RuleSet {
    override val allowedKeys: Set<KeyType> = KeyType.entries.toSet()
    override val maxPeriodMonths: Long = 12
    override val areaHintTolerance: BigDecimal = BigDecimal("0.0001")
    override val areaBlockerTolerance: BigDecimal = BigDecimal("0.01")
    override val vacantUnitOccupants: BigDecimal = BigDecimal.ONE
    override val maxSurchargePercent: BigDecimal = BigDecimal.TEN
    override val co2Model: Co2Model? = null

    override val heatingDegreeDays: List<Fraction>? = null

    override fun categoryLabel(category: CostCategory): String = CATEGORY_LABELS.getValue(category)

    override fun categoryExplanation(category: CostCategory): String = categoryLabel(category)

    override fun categoryHint(category: CostCategory): String? = null

    override fun isCo2Priced(energySource: String?): Boolean = false

    override fun energySourceLabel(energySource: String): String = energySource

    override fun keyLabel(type: KeyType): String =
        when (type) {
            KeyType.LIVING_AREA -> "Wohnfläche"
            KeyType.OCCUPANTS -> "Personen"
            KeyType.UNITS -> "Wohneinheiten"
            KeyType.OWNERSHIP_SHARE -> "Miteigentumsanteile"
            KeyType.CUSTOM -> "Sonderschlüssel"
            KeyType.CONSUMPTION -> "Verbrauch"
            KeyType.METER -> "Verbrauch laut Zähler"
        }

    override fun keyUnit(
        type: KeyType,
        customName: String?,
    ): String =
        when (type) {
            KeyType.LIVING_AREA -> "m²"
            KeyType.OCCUPANTS -> "Personen"
            KeyType.UNITS -> "Einheiten"
            KeyType.OWNERSHIP_SHARE -> "MEA"
            KeyType.CUSTOM -> customName ?: "Anteile"
            KeyType.CONSUMPTION -> "Verbrauchseinheiten"
            KeyType.METER -> "Verbrauchseinheiten"
        }

    /** Test and default rule sets have every feature, with the HeizkostenV figures of [DEFAULT_HEATING_COST_SPLIT]. */
    override val features: Set<RuleFeature> get() = RuleFeature.entries.toSet()

    override val heatingCostSplit: HeatingCostSplitRules? get() = DEFAULT_HEATING_COST_SPLIT

    override fun meterTypeLabel(type: MeterType): String = METER_TYPES.getValue(type).first

    override fun meterUnit(type: MeterType): String = METER_TYPES.getValue(type).second

    override fun warningText(
        code: String,
        params: Map<String, String>,
    ): String {
        val template = WARNING_TEXTS[code] ?: return code
        return params.entries.fold(template) { text, (k, v) -> text.replace("{$k}", v) }
    }

    public companion object {
        public val METER_TYPES: Map<MeterType, Pair<String, String>> =
            mapOf(
                MeterType.COLD_WATER to ("Kaltwasser" to "m³"),
                MeterType.HOT_WATER to ("Warmwasser" to "m³"),
                MeterType.HEAT to ("Wärme" to "kWh"),
                MeterType.HEAT_COST_ALLOCATOR to ("Heizkostenverteiler" to "Einheiten"),
                MeterType.HOT_WATER_HEAT to ("Wärme für Warmwasser" to "kWh"),
                MeterType.ELECTRICITY to ("Strom" to "kWh"),
                MeterType.GAS to ("Gas" to "m³"),
            )

        public val DEFAULT_HEATING_COST_SPLIT: HeatingCostSplitRules =
            HeatingCostSplitRules(
                minConsumptionPercent = BigDecimal(50),
                maxConsumptionPercent = BigDecimal(70),
                hotWaterFactor = BigDecimal("2.5"),
                baseTemperature = BigDecimal(10),
                areaKwhPerM2 = BigDecimal(32),
                netCalorificValues = mapOf("HEIZOEL" to BigDecimal(10), "ERDGAS" to BigDecimal(10), "FLUESSIGGAS" to BigDecimal(13)),
                grossToNetDivisor = BigDecimal("1.11"),
            )

        public val CATEGORY_LABELS: Map<CostCategory, String> =
            mapOf(
                CostCategory.GRUNDSTEUER to "Grundsteuer",
                CostCategory.WASSERVERSORGUNG to "Wasserversorgung",
                CostCategory.ENTWAESSERUNG to "Entwässerung",
                CostCategory.HEIZUNG to "Heizung",
                CostCategory.WARMWASSER to "Warmwasser",
                CostCategory.HEIZUNG_UND_WARMWASSER to "Heizung und Warmwasser",
                CostCategory.AUFZUG to "Aufzug",
                CostCategory.STRASSENREINIGUNG_MUELL to "Straßenreinigung und Müllbeseitigung",
                CostCategory.GEBAEUDEREINIGUNG_UNGEZIEFER to "Gebäudereinigung und Ungezieferbekämpfung",
                CostCategory.GARTENPFLEGE to "Gartenpflege",
                CostCategory.BELEUCHTUNG to "Beleuchtung",
                CostCategory.SCHORNSTEINREINIGUNG to "Schornsteinreinigung",
                CostCategory.VERSICHERUNG to "Sach- und Haftpflichtversicherung",
                CostCategory.HAUSWART to "Hauswart",
                CostCategory.ANTENNE_BREITBAND to "Gemeinschaftsantenne und Breitbandnetz",
                CostCategory.KABELFERNSEHEN to "Kabelfernsehen (Sammelvertrag)",
                CostCategory.WAESCHEPFLEGE to "Einrichtungen für die Wäschepflege",
                CostCategory.SONSTIGE to "Sonstige Betriebskosten",
                CostCategory.INSTANDHALTUNG to "Instandhaltung und Reparaturen",
                CostCategory.VERWALTUNG to "Verwaltung",
                CostCategory.BANKGEBUEHREN to "Bankgebühren",
                CostCategory.RUECKLAGE to "Instandhaltungsrücklage",
                CostCategory.ABSCHREIBUNG to "Abschreibung",
            )

        /** Texts of the Stage 13 features (also in the 2028 rule set's texts.json). */
        public val NEW_WARNING_TEXTS: Map<String, String> =
            mapOf(
                "METER_MISSING" to "Für die Wohnung {unit} ist kein Zähler „{meterType}“ erfasst. Ihr Verbrauch zählt mit 0.",
                "METER_READING_MISSING" to
                    "Für den Zähler „{meter}“ ({unit}) fehlt der Stand zum {date}. Ohne ihn kann der Verbrauch nicht berechnet werden.",
                "METER_READING_DECREASING" to
                    "Der Stand des Zählers „{meter}“ ({unit}) ist am {date} kleiner als vorher. Bitte die Ablesung prüfen; nach einem Zählertausch den neuen Zähler getrennt erfassen.",
                "METER_SPLIT_BY_DAYS" to
                    "Für den Zähler „{meter}“ ({unit}) fehlt der Stand beim Mieterwechsel. Der Verbrauch wird nach Tagen aufgeteilt.",
                "HEATING_SPLIT_WITH_IMPORT" to
                    "Es sind Ergebnisse eines Messdienstes und eine eigene Heizkostenverteilung erfasst. Es gelten die Ergebnisse des Messdienstes.",
                "HEATING_SPLIT_PERCENT_INVALID" to "Der Verbrauchsanteil muss zwischen {min} und {max} % liegen.",
                "HEATING_HOT_WATER_METHOD_MISSING" to
                    "Für die Kosten von Heizung und Warmwasser fehlt, wie der Warmwasseranteil bestimmt wird. Sie werden vollständig als Heizkosten verteilt.",
                "HEATING_FUEL_MISSING" to "Für den Warmwasseranteil fehlt der Brennstoffverbrauch der Heizung.",
                "HEATING_HOT_WATER_SHARE_INVALID" to
                    "Der berechnete Warmwasseranteil ist größer als der gesamte Brennstoffverbrauch. Bitte Zählerstände und Brennstoffmenge prüfen.",
                "HEATING_CONSUMPTION_MISSING" to
                    "Für {part} ist kein Verbrauch abgelesen. Die Kosten werden vollständig nach Wohnfläche verteilt.",
                "CO2_INSTALLATION_DATE_MISSING" to
                    "Für die Heizung fehlt das Einbaudatum. NELA teilt die CO2-Kosten nach dem Stufenmodell; für neu eingebaute Anlagen kann die hälftige Teilung gelten.",
            )

        /** Warning texts by code; `{name}` placeholders are filled from the warning's parameters. */
        public val WARNING_TEXTS: Map<String, String> =
            mapOf(
                "PERIOD_TOO_LONG" to
                    "Der Abrechnungszeitraum ist länger als {months} Monate. Eine Abrechnung darf höchstens 12 Monate umfassen.",
                "AREA_MISMATCH" to
                    "Die Wohnflächen der Wohnungen ({units} m²) ergeben nicht die Gesamtwohnfläche des Hauses ({total} m²).",
                "TENANCY_UNKNOWN_UNIT" to "Das Mietverhältnis {tenancy} gehört zu keiner erfassten Wohnung.",
                "TENANCY_OVERLAP" to
                    "Die Mietverhältnisse {first} und {second} überschneiden sich in derselben Wohnung. Die doppelten Tage werden nur einmal gezählt.",
                "TENANCY_ENDS_BEFORE_START" to "Das Mietverhältnis {tenancy} endet vor seinem Beginn.",
                "COST_WITHOUT_KEY" to "Für die Kosten „{cost}“ ist kein Verteilerschlüssel gewählt. Sie werden noch nicht verteilt.",
                "COST_INVALID_AMOUNTS" to
                    "Die Beträge der Kosten „{cost}“ passen nicht zusammen: der umlagefähige Teil muss zwischen 0 und dem Gesamtbetrag liegen, der Lohnanteil zwischen 0 und dem umlagefähigen Teil.",
                "COST_LABOUR_WITHOUT_TYPE" to
                    "Für den Lohnanteil der Kosten „{cost}“ fehlt die Art (haushaltsnahe Dienstleistung oder Handwerkerleistung).",
                "COST_OUTSIDE_PERIOD" to "Die Kosten „{cost}“ betreffen keinen Tag des Abrechnungszeitraums und fließen nicht ein.",
                "COST_NOT_PASSABLE" to
                    "„{cost}“ ({category}) kann nicht auf Mieter umgelegt werden (§ 1 Abs. 2 BetrKV). Der Betrag wird dem Vermieter zugeordnet.",
                "COST_NOT_PASSABLE_CABLE_TV" to
                    "Kabelfernsehen über einen Sammelvertrag kann seit dem 1. Juli 2024 nicht mehr umgelegt werden. „{cost}“ wird dem Vermieter zugeordnet.",
                "KEY_NOT_ALLOWED" to "Der Verteilerschlüssel {key} ist für „{cost}“ nicht zulässig.",
                "KEY_WITHOUT_UNITS" to "Für „{cost}“ ergibt der Schlüssel {key} keine Anteile. Bitte die Schlüsselwerte prüfen.",
                "CONSUMPTION_UNKNOWN_CONSUMER" to "Für „{cost}“ ist ein Verbrauch für {consumer} erfasst, das es im Zeitraum nicht gibt.",
                "HEATING_DOUBLE_COUNTED" to
                    "„{cost}“ ist als Heiz- oder Warmwasserkosten erfasst, obwohl die Heizkosten vom Messdienst übernommen werden. Sie würden doppelt abgerechnet.",
                "HEATING_NOT_BY_CONSUMPTION" to
                    "„{cost}“ wird nicht nach Verbrauch abgerechnet. Mieter dürfen ihren Anteil dann um 15 % kürzen (§ 12 HeizkostenV).",
                "HEATING_SPLIT_WITHOUT_READING" to
                    "Das Messergebnis der Wohnung {unit} wird nach Tagen auf die Mietverhältnisse verteilt, weil es keine Zwischenablesung gibt.",
                "COST_OTHER_MUST_BE_NAMED" to
                    "„{cost}“ ist als sonstige Betriebskosten erfasst. Diese sind nur umlagefähig, wenn sie im Mietvertrag einzeln genannt sind.",
                "CO2_SPLIT_MISSING" to
                    "Für die Heizung mit {energy} fehlen die CO2-Angaben. Ohne Aufteilung dürfen Mieter ihre Heizkosten um 3 % kürzen.",
                "HEATING_UNKNOWN_UNIT" to
                    "Ein Heizkostenergebnis gehört zu keiner erfassten Wohnung oder keinem Mietverhältnis dieser Wohnung ({unit}).",
                "CO2_WITHOUT_HEATING" to "Die CO2-Kosten können nicht verteilt werden, weil keine Heizkosten erfasst sind.",
                "PREPAYMENTS_MISSING" to "Für das Mietverhältnis {tenancy} sind keine Vorauszahlungen erfasst.",
                "SURCHARGE_OUT_OF_RANGE" to "Der Zuschlag auf die neuen Vorauszahlungen muss zwischen 0 und {max} % liegen.",
            ) + NEW_WARNING_TEXTS
    }
}
