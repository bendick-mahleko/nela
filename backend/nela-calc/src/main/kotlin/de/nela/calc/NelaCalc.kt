package de.nela.calc

/**
 * Entry point of the calculation engine (Software Design §4).
 *
 * Stage 1 only sets up the library and its purity rules. `StatementEngine.calculate(input, rules)`,
 * `PeriodInput`, `PeriodResult` and the rule sets follow in Stages 2 and 3 of the build plan.
 */
public object NelaCalc {
    /**
     * Version of the engine. Stored with every finalised statement (design decision N5), so a
     * statement can be recalculated with the same engine years later.
     */
    public const val ENGINE_VERSION: String = "0.1.0"
}
