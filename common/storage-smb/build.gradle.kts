plugins { `java-library` }

group = rootProject.group
version = rootProject.version
repositories { mavenCentral() }
java.toolchain.languageVersion.set(JavaLanguageVersion.of(21))

val integrationTest by sourceSets.creating
configurations[integrationTest.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[integrationTest.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get())

dependencies {
    api(project(":common:storage-api"))
    implementation(libs.smbj)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
    add("integrationTestImplementation", libs.testcontainers)
    add("integrationTestImplementation", libs.testcontainers.junit)
    add("integrationTestImplementation", libs.junit.jupiter)
}

tasks.register<Test>("integrationTest") {
    testClassesDirs = integrationTest.output.classesDirs
    classpath = integrationTest.runtimeClasspath
    useJUnitPlatform()
}
tasks.test { useJUnitPlatform() }
