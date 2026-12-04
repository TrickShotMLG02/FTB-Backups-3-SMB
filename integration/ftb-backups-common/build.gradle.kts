plugins { `java-library`; jacoco }

group = rootProject.group
version = rootProject.version
repositories { mavenCentral() }
java.toolchain.languageVersion.set(JavaLanguageVersion.of(21))

dependencies {
    api(project(":common:backup"))
    api(project(":common:storage-api"))
    implementation(project(":common:storage-smb"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test { useJUnitPlatform() }
tasks.jacocoTestReport { dependsOn(tasks.test); reports { xml.required.set(true); html.required.set(true) } }
repositories { mavenCentral() }
