plugins {
    kotlin("jvm") version "2.2.20"
    id("com.vanniktech.maven.publish") version "0.34.0"
}

group = "com.periscopiq"
version = "0.1.0"

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
}

mavenPublishing {
    coordinates("com.periscopiq", "android-sdk", version.toString())
    publishToMavenCentral()
    signAllPublications()

    pom {
        name.set("PeriscopIQ Android SDK")
        description.set("Privacy-first product analytics SDK for Android.")
        url.set("https://github.com/periscopiq/periscopiq-kotlin")
        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/licenses/MIT")
            }
        }
        developers {
            developer {
                id.set("periscopiq")
                name.set("PeriscopIQ")
            }
        }
        scm {
            url.set("https://github.com/periscopiq/periscopiq-kotlin")
            connection.set("scm:git:git://github.com/periscopiq/periscopiq-kotlin.git")
            developerConnection.set("scm:git:ssh://git@github.com/periscopiq/periscopiq-kotlin.git")
        }
    }
}
