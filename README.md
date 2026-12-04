# FTB Backups SMB

FTB Backups SMB replicates FTB Backups 3 ZIP archives to an SMB share. Verified targets are Minecraft 1.21.1 on NeoForge 21.1.172 and Minecraft 26.1.2 on NeoForge 26.1.2.130. Install FTB Backups 3, FTB Library, their required dependencies, and this addon on the server and clients that use FTB's backup restoration screen. Use Java 21 for Minecraft 1.21.1 and Java 25 for Minecraft 26.1.2.

## Configure

On startup, the addon creates `config/ftbbackupssmb.toml`. Set the SMB host, share, username and optional directory there. Set `password_env` to the name of an environment variable, then provide the password through that variable to the Minecraft process. The password itself is never written to the config. The default verification mode is `SHA256`; signing is required by default, while encryption is optional.

For Minecraft 1.21.1, set `archival_plugin: "ftbbackupssmb:smb"` in `config/ftbbackups3-server.snbt`. For Minecraft 26.1.2, set the same value in `config/ftbbackups3-server.json5`; FTB Backups 3 26.1.2.3 reads this setting from its server config file, not its GUI. The addon creates the usual local ZIP first, verifies its SMB copy, and returns its local archive size to FTB. Keep local ZIP archives enabled: remote-only backups are not supported. FTB's local retention does not delete remote archives; remote retention is not automatic.

## Build

Run `./gradlew clean build` (Windows: `gradlew.bat clean build`). The NeoForge distribution JARs are written to `platforms/neoforge/mc-1.21.1/build/libs/` and `platforms/neoforge/mc-26.1.2/build/libs/`.
