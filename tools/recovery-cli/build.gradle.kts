plugins {
    application
    jacoco
}

group = rootProject.group
version = rootProject.version
repositories { mavenCentral() }

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

application {
    applicationName = "ftbbackupssmb-recovery"
    mainClass.set("com.trickshotmlg.ftbbackupssmb.recovery.RecoveryApplication")
}

dependencies {
    implementation(project(":integration:ftb-backups-common"))
    implementation(libs.tomlj)
    runtimeOnly(libs.slf4j.simple)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(project(":common:storage-smb"))
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test { useJUnitPlatform() }

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("ftbbackupssmb-recovery.properties") {
        expand("version" to project.version)
    }
}

distributions {
    main {
        contents {
            from(rootProject.file("LICENSE"))
            from(rootProject.file("platforms/neoforge/common/src/main/resources/META-INF/licenses")) {
                into("licenses")
                exclude("THIRD-PARTY-NOTICES.txt")
            }
        }
    }
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports { xml.required.set(true); html.required.set(true) }
}
