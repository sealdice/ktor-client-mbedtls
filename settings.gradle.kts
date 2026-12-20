rootProject.name = "ktor-client-mbedtls"

dependencyResolutionManagement {
    repositories {
        providers.gradleProperty("smokeRepo").orNull?.let { repo ->
            maven(repo) { content { includeGroup("io.github.sealdice") } }
        }
        mavenCentral()
    }
}

include("smoke")
