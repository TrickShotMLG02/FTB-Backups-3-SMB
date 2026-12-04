# FTBBackupsSMB

FTBBackupsSMB is an unofficial addon for FTB Backups 3. It adds native SMB storage by creating the local ZIP once, then verifying and publishing that archive to an SMB share without requiring an operating-system SMB mount. The project is licensed under [Apache-2.0](LICENSE); bundled dependencies retain their own licenses and notices.

## Compatibility

Install the matching NeoForge, FTB Backups 3, FTB Library and Architectury dependencies for the selected target. The addon must be installed wherever FTB's graphical restoration screen is used.

| Minecraft | Java | NeoForge | FTB Backups 3 | FTB Library | Notes |
| --- | ---: | --- | --- | --- | --- |
| 1.21.1 | 21 | 21.1.172 | 21.1.5 | 2101.1.31 | Verified |
| 1.21.11 | 21 | 21.11.48 | 21.11.0 | 2111.1.0 | Experimental; tested FTB releases are beta |
| 26.1.2 | 25 | 26.1.2.130 | 26.1.2.3 | 26.1.2.12 | Verified |

These are the tested versions; other patch versions are not implied to be compatible. Architectury is required by the tested 1.21.x installations.

Download the JAR for the matching Minecraft target from the project release and place it in the `mods` directory on the server and on clients that use FTB's restore screen. Install the listed FTB and NeoForge dependencies as well. On startup, the addon creates `config/ftbbackupssmb.toml`.

Select the plugin in FTB Backups 3's server configuration:

- Minecraft 1.21.1: `config/ftbbackups3-server.snbt`, with `archival_plugin: "ftbbackupssmb:smb"`
- Minecraft 1.21.11 and 26.1.2: `config/ftbbackups3-server.json5`, with `archival_plugin: "ftbbackupssmb:smb"`

The plugin ID is `ftbbackupssmb:smb`.

## Configuration

Example `config/ftbbackupssmb.toml` values:

```toml
[smb]
host = "nas.example.net"
port = 445
share = "backups"
directory = "minecraft/survival"
domain = ""
username = "minecraft-backup"
password_env = "FTB_SMB_PASSWORD"
password = "replace-with-a-server-local-password"

[connection]
connect_timeout_seconds = 10
socket_timeout_seconds = 60
require_signing = true
require_encryption = false

[backup]
verification = "SHA256"
delete_local_after_upload = false

[retention]
enabled = false
owner_id = "survival"
max_backups = 20
max_age_days = 0
max_total_size_gib = 0
```

Set the `FTB_SMB_PASSWORD` environment variable on the server to use it; a non-empty environment value takes precedence over `password`. If it is unset or empty, the configured password is used. Set `password_env = ""` to disable environment lookup. Direct passwords are stored in plaintext in this server-local file, so limit file access. Resolved environment values are not written back to the file, and credentials are not synchronized to clients. The addon configuration is excluded from backup manifests.

SHA-256 verification is the default. Local archive deletion and remote retention both require SHA-256 verification. Local deletion defaults to `false`; when enabled it removes only the newly created local ZIP after successful remote publication and current-archive integrity verification. The local ZIP still requires temporary disk space during creation and upload.

## Remote retention

Remote retention is disabled by default and is independent of FTB's local retention. When enabled, it manages only archives registered under the configured owner in the selected remote directory. Existing and otherwise unmanaged archives are not adopted. The current backup and newest managed backup are protected; count, age and combined-size limits are not strict SMB share quotas.

Use a distinct owner ID and disjoint archive names for each server sharing a directory; a separate remote directory per Minecraft server is preferable. Concurrent management of the same retention namespace by separate server processes is unsupported. Do not externally replace or reuse managed archive filenames. SMB path verification followed by deletion is not atomic.

## Recovery

Stop the affected server or world before restoring. Keep a copy of the current destination data, then download the intended remote ZIP. If an ownership record is available under `.ftbbackupssmb/<owner_id>/`, compare the downloaded size and SHA-256 digest with that record (`sha256sum` on Linux/macOS or `Get-FileHash -Algorithm SHA256 <file>` in PowerShell).

FTB's graphical restore list is based on its local backup index, not a scan of arbitrary ZIP files. If the FTB entry still exists, put the downloaded ZIP at the local path expected by that entry and select it through FTB's restore screen. A ZIP without an existing index entry will not appear there; do not fabricate index metadata. In that case, extract the archive to a separate offline directory with a ZIP utility, inspect the extracted layout, and copy the intended world/server files into a separate destination. Check the restored files before starting the server or world. The addon does not automatically discover or download remote archives, and it does not provide a standalone restore command.

Deleting a local ZIP can leave an FTB index entry referring to a missing file. SMB verification cannot protect an archive from later NAS failure, corruption or deletion. Graphical client restoration has not been verified.

## Build

Run `./gradlew clean build` (Windows: `gradlew.bat clean build`). Each independently distributable NeoForge JAR is written to its target's `platforms/neoforge/mc-<version>/build/libs/` directory.
