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

val integrationTest by sourceSets.creating
integrationTest.compileClasspath += sourceSets.main.get().output
integrationTest.runtimeClasspath += sourceSets.main.get().output
configurations[integrationTest.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[integrationTest.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get())

dependencies {
    implementation(project(":integration:ftb-backups-common"))
    implementation(project(":common:storage-smb"))
    implementation(libs.tomlj)
    implementation(libs.gson)
    runtimeOnly(libs.slf4j.simple)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    add("integrationTestImplementation", libs.testcontainers)
    add("integrationTestImplementation", libs.testcontainers.junit)
    add("integrationTestRuntimeOnly", libs.slf4j.simple)
}

tasks.test {
    useJUnitPlatform()
    systemProperty("ftbbackupssmb.test.version", project.version.toString())
}

tasks.register<Test>("integrationTest") {
    dependsOn(tasks.named("installDist"))
    testClassesDirs = integrationTest.output.classesDirs
    classpath = integrationTest.runtimeClasspath
    useJUnitPlatform()
    systemProperty("ftbbackupssmb.test.version", project.version.toString())
    failOnNoDiscoveredTests = true
}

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
