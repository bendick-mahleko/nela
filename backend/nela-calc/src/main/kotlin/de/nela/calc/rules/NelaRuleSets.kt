package de.nela.calc.rules

import de.nela.calc.time.DateRange
import java.time.LocalDate

/**
 * Rules for statement periods ending in 2026: the beta landlords recalculate their 2026
 * statements with it (build plan Stage 11).
 */
public object RuleSet2026 : TableRuleSet(
    version = "2026.1.0",
    periodsEnding = DateRange(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31)),
    tableId = "2026",
)

/** Rules for statement periods ending in 2027: the first paid season (launch 2 Jan 2028). */
public object RuleSet2027 : TableRuleSet(
    version = "2027.1.0",
    periodsEnding = DateRange(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 12, 31)),
    tableId = "2027",
)

/**
 * Rules for statement periods ending in 2028 (Release 1.1, build plan Stage 13): the 2027 rules plus
 * meters and readings (PT-05), the HeizkostenV split (CA-05) and the half-and-half CO2 split for newly
 * installed gas, oil and LPG heating (BR-08). The BR-08 parameters are provisional until the lawyer
 * has answered docs/legal/frage-co2-5050.md (see the tables' reviewStatus).
 */
public object RuleSet2028 : TableRuleSet(
    version = "2028.1.0",
    periodsEnding = DateRange(LocalDate.of(2028, 1, 1), LocalDate.of(2028, 12, 31)),
    tableId = "2028",
)

/** All released rule sets. */
public object NelaRuleSets {
    /** Released rule sets, oldest first. */
    public val released: List<RuleSet> = listOf(RuleSet2026, RuleSet2027, RuleSet2028)

    public val all: RuleSets = RuleSets(released)
}
