plugins { alias(libs.plugins.neoforge.moddev); jacoco }

repositories {
    maven("https://maven.ftb.dev/releases") { content { includeGroup("dev.ftb.mods") } }
    maven("https://maven.architectury.dev") { content { includeGroup("dev.architectury") } }
    mavenCentral()
}

group = rootProject.group
version = rootProject.version
base { archivesName.set("ftbbackupssmb-neoforge-1.21.1") }
java.toolchain.languageVersion.set(JavaLanguageVersion.of(21))

val integrationTest by sourceSets.creating
sourceSets.main {
    java.srcDir("../common/src/main/java")
    resources.srcDir("../common/src/main/resources")
}
sourceSets.test { java.srcDir("../common/src/test/java") }
val sharedIntegrationSourceSet = project(":integration:ftb-backups-common")
    .extensions.getByType<SourceSetContainer>().named("main")
integrationTest.compileClasspath += sourceSets.main.get().output
integrationTest.runtimeClasspath += sourceSets.main.get().runtimeClasspath
configurations[integrationTest.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[integrationTest.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get())

neoForge {
    version = "21.1.172"
    addModdingDependenciesTo(sourceSets.test.get())
    addModdingDependenciesTo(integrationTest)
    runs {
        create("server") { server(); programArgument("--nogui") }
    }
    mods { create("ftbbackupssmb") {
        sourceSet(sourceSets.main.get())
        sourceSet(sharedIntegrationSourceSet.get())
        sourceSet(integrationTest)
    } }
}

dependencies {
    implementation(project(":common:backup"))
    implementation(project(":integration:ftb-backups-common")) {
        exclude(group = "org.slf4j", module = "slf4j-api")
    }
    implementation(project(":common:storage-smb")) {
        exclude(group = "org.slf4j", module = "slf4j-api")
    }
    jarJar("com.hierynomus:smbj:0.15.0") {
        exclude(group = "org.slf4j", module = "slf4j-api")
    }
    jarJar(libs.asn.one) { exclude(group = "org.slf4j", module = "slf4j-api") }
    jarJar(libs.mbassador)
    jarJar(libs.bouncycastle)
    add("additionalRuntimeClasspath", "com.hierynomus:smbj:0.15.0")

    compileOnly("dev.ftb.mods:ftb-backups-3:21.1.5")
    runtimeOnly("dev.ftb.mods:ftb-backups-3:21.1.5")
    runtimeOnly("dev.ftb.mods:ftb-library-neoforge:2101.1.31")

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation("dev.ftb.mods:ftb-backups-3:21.1.5")
    testRuntimeOnly(libs.junit.launcher)
    add("integrationTestImplementation", platform(libs.junit.bom))
    add("integrationTestImplementation", libs.junit.jupiter)
    add("integrationTestRuntimeOnly", libs.junit.launcher)
    add("integrationTestImplementation", libs.testcontainers)
}

val embeddedProjectOutputs = listOf(
    ":common:storage-api",
    ":common:archival",
    ":common:backup",
    ":common:storage-smb",
    ":integration:ftb-backups-common",
).map { projectPath ->
    project(projectPath).extensions.getByType<SourceSetContainer>().named("main").map { it.output }
}
tasks.jar {
    embeddedProjectOutputs.forEach { output -> from(output) }
}

tasks.test { useJUnitPlatform() }
tasks.register<Test>("integrationTest") {
    testClassesDirs = integrationTest.output.classesDirs
    classpath = integrationTest.runtimeClasspath
    useJUnitPlatform()
    failOnNoDiscoveredTests = true
}
tasks.jacocoTestReport { dependsOn(tasks.test); reports { xml.required.set(true); html.required.set(true) } }
tasks.register<JacocoReport>("jacocoIntegrationTestReport") {
    dependsOn(tasks.test, "integrationTest")
    executionData(fileTree(layout.buildDirectory).include("jacoco/test.exec", "jacoco/integrationTest.exec"))
    sourceSets(sourceSets.main.get())
    reports { xml.required.set(true); html.required.set(true) }
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("META-INF/neoforge.mods.toml") { expand("version" to project.version) }
}
