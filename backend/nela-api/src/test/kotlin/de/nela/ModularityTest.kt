package de.nela

import com.tngtech.archunit.core.domain.JavaClass
import org.junit.jupiter.api.Test
import org.springframework.modulith.core.ApplicationModules
import org.springframework.modulith.docs.Documenter
import kotlin.test.assertTrue

/**
 * Enforces the module rules of Software Design §3 on every build: no cycles, no access to
 * another module's internals, only declared dependencies. Modules call downward and talk
 * sideways only through domain events or published interfaces.
 */
class ModularityTest {
    // nela-calc (de.nela.calc) is a library, not an application module, although its package sits
    // below de.nela (ADR 0001), as invoice-core is in ERIKA.
    private val modules = ApplicationModules.of(NelaApplication::class.java, JavaClass.Predicates.resideInAPackage("de.nela.calc.."))

    @Test
    fun `module boundaries are respected`() {
        modules.verify()
    }

    @Test
    fun `the six feature modules of the design exist`() {
        val names = modules.map { it.identifier.toString() }.toSet()
        listOf("properties", "tenancies", "costs", "periods", "statements", "deadlines", "platform").forEach {
            assertTrue(it in names, "module $it missing; found $names")
        }
    }

    @Test
    fun `writes module documentation`() {
        // Output: build/spring-modulith-docs (component diagrams and module canvases).
        Documenter(modules).writeDocumentation()
    }
}
