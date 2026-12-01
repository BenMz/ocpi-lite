// Plugin versions are declared once here and applied in the subprojects.
plugins {
    kotlin("jvm") version "2.3.21" apply false
    kotlin("plugin.allopen") version "2.3.21" apply false
    id("com.google.devtools.ksp") version "2.3.14" apply false
    id("io.micronaut.application") version "4.6.2" apply false
    id("com.gradleup.shadow") version "8.3.9" apply false
}

allprojects {
    group = "io.ocpilite"
    version = "0.1.0"
    repositories { mavenCentral() }
}
