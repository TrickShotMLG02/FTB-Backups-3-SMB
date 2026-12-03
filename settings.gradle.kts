pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://maven.neoforged.net/releases")
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        maven("https://maven.ftb.dev/releases") { content { includeGroup("dev.ftb.mods") } }
        mavenCentral()
    }
}

rootProject.name = "FTBBackupsSMB"
include(":platforms:neoforge:mc-1.21.1")
