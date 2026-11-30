rootProject.name = "nela-backend"

// nela-calc: the pure calculation engine (no Spring, no database, no clock; ADR 0001).
// nela-api: the Spring Boot application; one image runs as the API or the worker.
include("nela-calc", "nela-api")

// invoice-core is shared with ERIKA and built from ERIKA's source at a pinned commit (ADR 0003).
// Locally it defaults to the ERIKA checkout next to this project; CI and the Docker build
// pass -Pnela.invoiceCoreDir=<path>.
val invoiceCoreDir =
    providers
        .gradleProperty("nela.invoiceCoreDir")
        .getOrElse("../../../../ERIKA/02-Impl/erika/invoice-core")
check(file(invoiceCoreDir).resolve("settings.gradle.kts").isFile) {
    "invoice-core not found at '$invoiceCoreDir'. Check out ERIKA's invoice-core and pass -Pnela.invoiceCoreDir=<path> (docs/dev-setup.md)."
}
includeBuild(invoiceCoreDir)

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}
