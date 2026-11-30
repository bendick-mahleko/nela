package de.nela.calc

import com.tngtech.archunit.base.DescribedPredicate.not
import com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Design decision N3: the engine is a pure function. The same input must always give the same
 * result, so a finalised statement can be reproduced years later (NF-12). This test fails the
 * build if engine code reaches for a framework, IO, randomness or the current time.
 */
class CalcPurityTest {
    private val engine =
        ClassFileImporter()
            .withImportOption(ImportOption.DoNotIncludeTests())
            .importPackages("de.nela.calc")

    @Test
    fun `engine code depends only on the JDK basics, Kotlin and itself`() {
        noClasses()
            .should()
            .dependOnClassesThat(
                not(
                    resideInAnyPackage(
                        "de.nela.calc..",
                        "java.lang..",
                        "java.math..",
                        "java.time..",
                        "java.util..",
                        "kotlin..",
                        "org.jetbrains.annotations..",
                    ),
                ),
            ).because("nela-calc has no Spring, database, file, network or other library dependencies (N3)")
            .check(engine)
    }

    @Test
    fun `engine code never reads the clock`() {
        val timeTypes =
            listOf(
                LocalDate::class.java,
                LocalDateTime::class.java,
                Instant::class.java,
                OffsetDateTime::class.java,
                ZonedDateTime::class.java,
            )
        timeTypes.forEach { type ->
            noClasses()
                .should()
                .callMethod(type, "now")
                .orShould()
                .callMethod(type, "now", ZoneId::class.java)
                .because("the period and all dates come from the input, never from the clock (N3)")
                .check(engine)
        }
        noClasses()
            .should()
            .dependOnClassesThat()
            .areAssignableTo(Clock::class.java)
            .orShould()
            .callMethod(System::class.java, "currentTimeMillis")
            .orShould()
            .callMethod(System::class.java, "nanoTime")
            .check(engine)
    }

    @Test
    fun `engine code uses no randomness`() {
        noClasses()
            .should()
            .dependOnClassesThat()
            .haveFullyQualifiedName("java.util.Random")
            .orShould()
            .dependOnClassesThat()
            .haveFullyQualifiedName("java.util.UUID")
            .orShould()
            .callMethod(Math::class.java, "random")
            .because("results must be deterministic (N3)")
            .check(engine)
    }
}
