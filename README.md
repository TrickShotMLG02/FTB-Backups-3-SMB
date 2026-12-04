# FTB Backups SMB

FTB Backups SMB replicates FTB Backups 3 ZIP archives to an SMB share. Verified targets are Minecraft 1.21.1 on NeoForge 21.1.172 and Minecraft 26.1.2 on NeoForge 26.1.2.130. Install FTB Backups 3, FTB Library, their required dependencies, and this addon on the server and clients that use FTB's backup restoration screen. Use Java 21 for Minecraft 1.21.1 and Java 25 for Minecraft 26.1.2.

## Configure

On startup, the addon creates `config/ftbbackupssmb.toml`. Set the SMB host, share, username and optional directory there. The addon uses a non-empty `password_env` value first (`FTB_SMB_PASSWORD` by default), then falls back to `password`. Set `password_env = ""` to disable environment lookup. Direct `password` values are stored in plaintext; restrict access to this server-local file. Existing configs without `password` continue to use its empty default. Credentials are not sent to clients. The default verification mode is `SHA256`; signing is required by default, while encryption is optional.

For Minecraft 1.21.1, set `archival_plugin: "ftbbackupssmb:smb"` in `config/ftbbackups3-server.snbt`. For Minecraft 26.1.2, set the same value in `config/ftbbackups3-server.json5`; FTB Backups 3 26.1.2.3 reads this setting from its server config file, not its GUI. The addon creates the local ZIP once, verifies its SMB copy, and returns the compressed size to FTB. `backup.delete_local_after_upload` defaults to `false`. When enabled, it requires SHA-256 read-back verification and removes only the newly created local archive after remote publication. The local ZIP still requires temporary disk space while it is created and uploaded. If remote upload fails, the local archive is retained immediately; FTB may later remove it under its own local retention policy. FTB metadata and listing still refer to local archive records, so remote-only entries may not be restorable from its GUI. Download a remote ZIP and restore it offline with the addon’s secure archive implementation. FTB local retention does not delete remote archives; remote retention is not automatic. A successful SMB check cannot protect against later NAS failure, corruption or deletion.

## Build

Run `./gradlew clean build` (Windows: `gradlew.bat clean build`). The NeoForge distribution JARs are written to `platforms/neoforge/mc-1.21.1/build/libs/` and `platforms/neoforge/mc-26.1.2/build/libs/`.
