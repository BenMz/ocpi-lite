plugins {
    // Lets Gradle download the JDK declared in `jvmToolchain(21)` if it isn't installed.
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.10.0"
}

rootProject.name = "ocpi-lite"

include("app", "simulator")
