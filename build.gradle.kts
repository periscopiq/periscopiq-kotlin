plugins {
    kotlin("jvm") version "2.2.20"
}

group = "com.periscopiq"
version = "0.1.0"

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnit()
    systemProperty("conformance.scenarios", rootProject.file("../../packages/conformance/scenarios.json").absolutePath)
}
