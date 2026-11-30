package de.nela.calc.pipeline

import de.nela.calc.model.Severity
import de.nela.calc.model.TraceEntry
import de.nela.calc.model.ValueId
import de.nela.calc.model.Warning
import de.nela.calc.rules.RuleSet
import java.math.BigDecimal
import java.util.TreeMap

/** Collects warnings with their German texts; the same code for the same subject is reported once. */
internal class Warnings(
    private val rules: RuleSet,
) {
    private val byKey = LinkedHashMap<Pair<String, String?>, Warning>()

    fun blocker(
        code: String,
        rule: String,
        subject: String?,
        vararg params: Pair<String, String>,
    ) = add(code, Severity.BLOCKER, rule, subject, params.toMap())

    fun hint(
        code: String,
        rule: String,
        subject: String?,
        vararg params: Pair<String, String>,
    ) = add(code, Severity.HINT, rule, subject, params.toMap())

    private fun add(
        code: String,
        severity: Severity,
        rule: String,
        subject: String?,
        params: Map<String, String>,
    ) {
        byKey.getOrPut(code to subject) { Warning(code, severity, rule, rules.warningText(code, params), subject) }
    }

    /** Blockers first, then by code and subject: independent of the input order. */
    fun sorted(): List<Warning> = byKey.values.sortedWith(compareBy<Warning>({ it.severity }, { it.code }, { it.subject ?: "" }))
}

/** Records how every value was computed (design decision N7). */
internal class Trace {
    private val entries = TreeMap<ValueId, TraceEntry>()

    fun record(
        id: String,
        formula: String,
        value: BigDecimal,
        inputs: Map<String, String> = emptyMap(),
    ) {
        entries[ValueId(id)] = TraceEntry(formula, value, inputs)
    }

    fun entries(): Map<ValueId, TraceEntry> = entries.toMap()
}

internal object Ids {
    fun cost(id: Any) = "cost/$id"

    fun unit(id: Any) = "unit/$id"

    fun tenancy(id: Any) = "tenancy/$id"
}
