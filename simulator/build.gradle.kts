// The partner simulator is a plain Kotlin program (no framework) so it can be used
// both as a CLI (`make demo`) and as a library from the app's integration tests.
plugins {
    kotlin("jvm")
    application
}

kotlin { jvmToolchain(21) }

application { mainClass.set("io.ocpilite.simulator.MainKt") }

dependencies {
    implementation(platform("com.fasterxml.jackson:jackson-bom:2.21.0"))
    api("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310")
    testImplementation(kotlin("test"))
}

tasks.test { useJUnitPlatform() }
