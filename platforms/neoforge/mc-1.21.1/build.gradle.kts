plugins { alias(libs.plugins.neoforge.moddev) }

repositories {
    maven("https://maven.ftb.dev/releases") { content { includeGroup("dev.ftb.mods") } }
    maven("https://maven.architectury.dev") { content { includeGroup("dev.architectury") } }
    mavenCentral()
}

group = rootProject.group
version = rootProject.version
base { archivesName.set("ftbbackupssmb-neoforge-1.21.1") }
java.toolchain.languageVersion.set(JavaLanguageVersion.of(21))

neoForge {
    version = "21.1.172"
    runs {
        create("server") { server(); programArgument("--nogui") }
    }
    mods { create("ftbbackupssmb") { sourceSet(sourceSets.main.get()) } }
}

dependencies {
    compileOnly("dev.ftb.mods:ftb-backups-3:21.1.5")
    runtimeOnly("dev.ftb.mods:ftb-backups-3:21.1.5")
    runtimeOnly("dev.ftb.mods:ftb-library-neoforge:2101.1.31")
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("META-INF/neoforge.mods.toml") { expand("version" to project.version) }
}
