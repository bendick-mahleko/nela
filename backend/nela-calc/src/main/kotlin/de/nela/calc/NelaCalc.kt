package de.nela.calc

/**
 * Entry point of the calculation engine (Software Design §4): `StatementEngine.calculate(input, rules)`.
 *
 * 1.1.0 (Release 1.1, build plan Stage 13): meters and readings, the HeizkostenV split and the
 * half-and-half CO2 split. Results of 0.1.0 inputs are unchanged (ReproducibilityTest).
 */
public object NelaCalc {
    /**
     * Version of the engine. Stored with every finalised statement (design decision N5), so a
     * statement can be recalculated with the same engine years later.
     */
    public const val ENGINE_VERSION: String = "1.1.0"
}
