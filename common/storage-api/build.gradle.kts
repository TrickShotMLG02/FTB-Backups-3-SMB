plugins { `java-library` }

group = rootProject.group
version = rootProject.version
repositories { mavenCentral() }
java.toolchain.languageVersion.set(JavaLanguageVersion.of(21))

dependencies {
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}
tasks.test { useJUnitPlatform() }
