import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.springframework.boot.gradle.plugin.SpringBootPlugin

// The NELA back end: one Spring Boot application, two runtime roles selected by profile
// (`api` = container nela-api, `worker` = container nela-worker). ADR 0001.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.openapi.generator)
    alias(libs.plugins.spotless)
}

group = "de.nela"
version = providers.environmentVariable("NELA_VERSION").getOrElse("0.1.0-SNAPSHOT")

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
        freeCompilerArgs.addAll("-Xjsr305=strict")
    }
}

dependencies {
    implementation(platform(SpringBootPlugin.BOM_COORDINATES))
    implementation(platform(libs.spring.modulith.bom))
    implementation(platform(libs.awssdk.bom))
    constraints {
        listOf("core", "el", "websocket").forEach { module ->
            implementation("org.apache.tomcat.embed:tomcat-embed-$module:${libs.versions.tomcat.get()}") {
                because("CVE-2026-118028 (critical) in Tomcat 11.0.27, which Spring Boot 4.2.0 brings")
            }
        }
    }

    // The pure engine (Stage 2) and the shared e-invoice reader (Stage 5).
    implementation(project(":nela-calc"))
    implementation(libs.invoice.core)

    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-session-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-mail")
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.pdfbox)
    implementation(libs.xmpbox)
    implementation(libs.liberation.fonts) { isTransitive = false }
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.springframework.modulith:spring-modulith-starter-core")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("software.amazon.awssdk:s3") {
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
    }
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.springframework.modulith:spring-modulith-starter-test")
    testImplementation("org.springframework.modulith:spring-modulith-docs")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testImplementation(libs.verapdf.validation.model)
    // Stage 9: certificates for the mutual-TLS tests of the ERIKA link.
    testImplementation("org.bouncycastle:bcpkix-jdk18on:${libs.versions.bouncycastle.get()}")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// ---------------------------------------------------------------------------
// Contract first (as in ERIKA): server interfaces and models are generated from
// ../../api/openapi.yaml. Controllers implement the generated interfaces, so a contract
// change the code doesn't follow fails compilation.
// ---------------------------------------------------------------------------
val openApiSpec = rootProject.layout.projectDirectory.file("../api/openapi.yaml")
val openApiOut = layout.buildDirectory.dir("generated/openapi")

openApiGenerate {
    generatorName = "kotlin-spring"
    // A file: URI, not a path: the spec parser misreads Windows paths ("E:\…") as URIs.
    inputSpec = openApiSpec.asFile.toURI().toString()
    outputDir = openApiOut.get().asFile.absolutePath
    apiPackage = "de.nela.contract.api"
    modelPackage = "de.nela.contract.model"
    generateApiTests = false
    generateModelTests = false
    generateApiDocumentation = false
    generateModelDocumentation = false
    cleanupOutput = true
    configOptions =
        mapOf(
            "interfaceOnly" to "true",
            "skipDefaultInterface" to "true",
            "useSpringBoot3" to "true",
            "useTags" to "true",
            "useBeanValidation" to "true",
            "documentationProvider" to "none",
            "annotationLibrary" to "none",
            "exceptionHandler" to "false",
            "gradleBuildFile" to "false",
            "enumPropertyNaming" to "UPPERCASE",
            "requestMappingMode" to "api_interface",
        )
}

tasks.openApiGenerate {
    inputs.file(openApiSpec)
}

sourceSets.main {
    kotlin.srcDir(openApiOut.map { it.dir("src/main/kotlin") })
}

tasks.compileKotlin { dependsOn(tasks.openApiGenerate) }

springBoot {
    buildInfo()
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "2g"
    // StatementPdfTest: -Pnela.updateSnapshots=true rewrites the PDF layout snapshots on purpose.
    systemProperty("nela.updateSnapshots", providers.gradleProperty("nela.updateSnapshots").getOrElse("false"))
    inputs.dir("src/test/resources").optional()
    // Integration tests need Docker (Testcontainers); containers are shared per JVM.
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

tasks.check { dependsOn(tasks.spotlessCheck) }
