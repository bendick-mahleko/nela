package de.nela.calc.rules.tables

/**
 * Reads a rule table shipped inside the nela-calc library (`/de/nela/calc/rulesets/<id>/<name>.json`).
 * The tables are part of the versioned library, so reading them keeps the engine deterministic; this
 * is the only place in nela-calc that may touch `java.io` (CalcPurityTest).
 */
internal object RuleTables {
    @Suppress("UNCHECKED_CAST")
    fun load(
        tableId: String,
        name: String,
    ): Map<String, Any?> {
        val path = "/de/nela/calc/rulesets/$tableId/$name.json"
        val bytes =
            RuleTables::class.java.getResourceAsStream(path)?.use { it.readBytes() }
                ?: throw IllegalStateException("Rule table $path is missing")
        return Json.parse(bytes.decodeToString()) as? Map<String, Any?>
            ?: throw IllegalStateException("Rule table $path is not a JSON object")
    }
}

/** Typed access to parsed JSON, failing with the path of a missing or mistyped value. */
internal class Table(
    private val values: Map<String, Any?>,
    private val path: String,
) {
    fun string(key: String): String = values[key] as? String ?: fail(key, "string")

    fun stringOrNull(key: String): String? = values[key] as? String

    fun decimal(key: String): java.math.BigDecimal =
        when (val v = values[key]) {
            is java.math.BigDecimal -> v
            is String -> java.math.BigDecimal(v)
            else -> fail(key, "number")
        }

    fun decimalOrNull(key: String): java.math.BigDecimal? = if (values[key] == null) null else decimal(key)

    fun boolean(key: String): Boolean = values[key] as? Boolean ?: fail(key, "boolean")

    fun booleanOrNull(key: String): Boolean? = values[key] as? Boolean

    @Suppress("UNCHECKED_CAST")
    fun table(key: String): Table = Table(values[key] as? Map<String, Any?> ?: fail(key, "object"), "$path.$key")

    @Suppress("UNCHECKED_CAST")
    fun list(key: String): List<Table> =
        (values[key] as? List<Any?> ?: fail(key, "array")).mapIndexed { i, v ->
            Table(v as? Map<String, Any?> ?: fail("$key[$i]", "object"), "$path.$key[$i]")
        }

    @Suppress("UNCHECKED_CAST")
    fun strings(key: String): Map<String, String> =
        (values[key] as? Map<String, Any?> ?: fail(key, "object")).mapValues { (k, v) -> v as? String ?: fail("$key.$k", "string") }

    fun keys(): Set<String> = values.keys

    fun has(key: String): Boolean = values[key] != null

    @Suppress("UNCHECKED_CAST")
    fun stringList(key: String): List<String> =
        (values[key] as? List<Any?> ?: fail(key, "array")).mapIndexed { i, v -> v as? String ?: fail("$key[$i]", "string") }

    private fun fail(
        key: String,
        type: String,
    ): Nothing = throw IllegalStateException("Rule table value $path.$key must be a $type")
}
