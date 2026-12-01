package de.nela.statements

import tools.jackson.databind.json.JsonMapper

/**
 * The texts of the letters and statements, versioned like the rule sets (ADR 0010): legal wording
 * lives in `templates/<version>.json`, never in code. A statement version records the template
 * version it was rendered with; a template version in use is never edited, a change is a new one.
 */
class LetterTemplates private constructor(
    val version: String,
    val reviewStatus: String,
    private val texts: Map<String, String>,
) {
    /** The text for [key] with `{name}` placeholders filled in. */
    fun text(
        key: String,
        vararg params: Pair<String, Any?>,
    ): String {
        var result = texts[key] ?: error("Template $version has no text $key")
        params.forEach { (name, value) -> result = result.replace("{$name}", value?.toString() ?: "") }
        return result
    }

    fun has(key: String): Boolean = key in texts

    companion object {
        private val versions = listOf("2027.1", "2028.1")
        private val loaded: Map<String, LetterTemplates> = versions.associateWith(::load)

        val CURRENT: LetterTemplates = loaded.getValue(versions.last())

        fun byVersion(version: String): LetterTemplates = loaded[version] ?: error("Unknown template version $version")

        private fun load(version: String): LetterTemplates {
            val stream =
                LetterTemplates::class.java.getResourceAsStream("/de/nela/statements/templates/$version.json")
                    ?: error("Template $version missing")
            val root = stream.use { JsonMapper.builder().build().readTree(it) }
            val texts = root.path("texts").properties().associate { (k, v) -> k to v.asString() }
            return LetterTemplates(root.path("version").asString(), root.path("reviewStatus").asString(), texts)
        }
    }
}
