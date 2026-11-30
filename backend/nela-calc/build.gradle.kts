import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The calculation engine (Software Design §4, ADR 0001): a pure library. It must not depend on
// Spring, a database, files, the network or the clock; CalcPurityTest enforces this.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.spotless)
    alias(libs.plugins.kover)
    `java-library`
}

group = "de.nela"
version = providers.environmentVariable("NELA_VERSION").getOrElse("0.1.0-SNAPSHOT")

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

kotlin {
    // Every public declaration is deliberate: the engine is released as a versioned library.
    explicitApi()
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        freeCompilerArgs.add("-Xjsr305=strict")
    }
}

dependencies {
    // Deliberately empty: only the Kotlin standard library.

    testImplementation(platform(libs.junit.bom))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.junit.jupiter:junit-jupiter-params")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testImplementation(libs.kotest.property)
    testImplementation(libs.archunit)
    testImplementation(libs.jackson.module.kotlin)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // ReproducibilityTest: -Pnela.updateSnapshots=true rewrites the stored result snapshots on purpose.
    systemProperty("nela.updateSnapshots", providers.gradleProperty("nela.updateSnapshots").getOrElse("false"))
    inputs.dir("src/test/resources")
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

spotless {
    kotlin {
        target("src/**/*.kt")
        ktlint(libs.versions.ktlint.get())
    }
}

// Build plan Stage 2 exit gate: 95% line coverage in nela-calc.
kover {
    reports {
        verify {
            rule("nela-calc line coverage (build plan Stage 2)") {
                minBound(95)
            }
        }
    }
}

tasks.check { dependsOn(tasks.spotlessCheck, tasks.named("koverVerify")) }
