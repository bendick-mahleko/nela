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
 * All released rule sets. Periods ending in 2028 need RuleSet2028, which carries the 50:50 CO2
 * split for heating systems under the July 2026 amendment (BR-08) once the lawyer has confirmed its
 * scope (build plan Stage 3 or 13).
 */
public object NelaRuleSets {
    /** Released rule sets, oldest first. */
    public val released: List<RuleSet> = listOf(RuleSet2026, RuleSet2027)

    public val all: RuleSets = RuleSets(released)
}
