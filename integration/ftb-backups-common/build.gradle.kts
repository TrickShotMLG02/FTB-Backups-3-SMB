plugins { `java-library`; jacoco }

group = rootProject.group
version = rootProject.version
repositories { mavenCentral() }
java.toolchain.languageVersion.set(JavaLanguageVersion.of(21))

val integrationTest by sourceSets.creating
integrationTest.compileClasspath += sourceSets.main.get().output
integrationTest.runtimeClasspath += sourceSets.main.get().output
configurations[integrationTest.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[integrationTest.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get())

dependencies {
    api(project(":common:backup"))
    api(project(":common:storage-api"))
    implementation(project(":common:storage-smb"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    add("integrationTestImplementation", libs.testcontainers)
    add("integrationTestImplementation", libs.junit.jupiter)
    add("integrationTestRuntimeOnly", libs.slf4j.simple)
}

tasks.test { useJUnitPlatform() }
tasks.jacocoTestReport { dependsOn(tasks.test); reports { xml.required.set(true); html.required.set(true) } }
tasks.register<Test>("integrationTest") {
    testClassesDirs = integrationTest.output.classesDirs
    classpath = integrationTest.runtimeClasspath
    useJUnitPlatform()
    failOnNoDiscoveredTests = true
}
tasks.register<JacocoReport>("jacocoIntegrationTestReport") {
    dependsOn(tasks.test, "integrationTest")
    executionData(fileTree(layout.buildDirectory).include("jacoco/test.exec", "jacoco/integrationTest.exec"))
    sourceSets(sourceSets.main.get())
    reports { xml.required.set(true); html.required.set(true) }
}
repositories { mavenCentral() }
