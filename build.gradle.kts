plugins {
    `java-library`
}

group = "com.trickshotmlg.ftbbackups3smb"
version = "0.2.0-SNAPSHOT"

java { toolchain.languageVersion.set(JavaLanguageVersion.of(21)) }

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test { useJUnitPlatform() }

subprojects {
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showExceptions = true
            showCauses = true
            showStackTraces = true
            if (name == "integrationTest") showStandardStreams = true
        }

        if (name == "integrationTest") {
            systemProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn")
            systemProperty("org.slf4j.simpleLogger.log.org.testcontainers", "info")
        }
    }
}
