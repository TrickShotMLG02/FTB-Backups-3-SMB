# FTB Backups SMB

FTB Backups SMB replicates FTB Backups 3 ZIP archives to an SMB share. The first target is Minecraft 1.21.1 on NeoForge 21.1.172. Install FTB Backups 3, FTB Library, their required dependencies, and this addon on the server and clients that use FTB's backup restoration screen.

## Configure

On startup, the addon creates `config/ftbbackupssmb.toml`. Set the SMB host, share, username and optional directory there. Set `password_env` to the name of an environment variable, then provide the password through that variable to the Minecraft process. The password itself is never written to the config. The default verification mode is `SHA256`; signing is required by default, while encryption is optional.

In `config/ftbbackups3-server.snbt`, set `archival_plugin: "ftbbackupssmb:smb"`. The addon creates the usual local ZIP first, verifies its SMB copy, and returns its local archive size to FTB. Keep local ZIP archives enabled: remote-only backups are not supported. FTB's local retention does not delete remote archives; remote retention is not automatic.

## Build

Java 21 is required. Run `./gradlew clean build` (Windows: `gradlew.bat clean build`). The NeoForge distribution JAR is written to `platforms/neoforge/mc-1.21.1/build/libs/`.
