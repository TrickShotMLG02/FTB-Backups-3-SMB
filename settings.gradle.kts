pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://maven.neoforged.net/releases")
    }
}

rootProject.name = "FTBBackupsSMB"
include(":platforms:neoforge:mc-1.21.1")
include(":platforms:neoforge:mc-1.21.11")
include(":platforms:neoforge:mc-26.1.2")
include(":common:storage-api", ":common:storage-smb", ":common:archival", ":common:backup")
include(":integration:ftb-backups-common")
include(":tools:recovery-cli")
