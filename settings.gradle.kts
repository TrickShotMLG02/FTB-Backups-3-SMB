pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://maven.neoforged.net/releases")
    }
}

rootProject.name = "FTBBackupsSMB"
include(":platforms:neoforge:mc-1.21.1")
include(":common:storage-api", ":common:storage-smb", ":common:archival", ":common:backup")
include(":integration:ftb-backups-common")
