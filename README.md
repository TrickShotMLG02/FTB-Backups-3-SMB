# FTBBackupsSMB

FTBBackupsSMB is an unofficial addon for FTB Backups 3. It adds native SMB2/SMB3 backup storage without an operating-system SMB mount. FTB creates a local ZIP, which the addon verifies and publishes to an SMB share. The project is licensed under [Apache-2.0](LICENSE); bundled dependencies retain their own licenses and notices.

## Compatibility

Install the matching NeoForge, FTB Backups 3, FTB Library and Architectury dependencies for the selected target. Install the addon on the server. It is also required in a client installation that uses FTB's graphical restoration screen, though graphical restoration has not been runtime-verified.

| Minecraft | Java | NeoForge | FTB Backups 3 | FTB Library | Notes |
| --- | ---: | --- | --- | --- | --- |
| 1.21.1 | 21 | 21.1.172 | 21.1.5 | 2101.1.31 | Verified |
| 1.21.11 | 21 | 21.11.48 | 21.11.0 | 2111.1.0 | Experimental; tested FTB releases are beta |
| 26.1.2 | 25 | 26.1.2.130 | 26.1.2.3 | 26.1.2.12 | Verified |

These are the tested versions; other patch versions are not implied to be compatible. Architectury is required by the tested 1.21.x installations.

Download the JAR matching the Minecraft target from the project release and place it in the server's `mods` directory. Also place it in a client installation's `mods` directory when using FTB's graphical restoration screen. Install the listed FTB and NeoForge dependencies as well. On startup, the addon creates `config/ftbbackupssmb.toml`.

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

Set the `FTB_SMB_PASSWORD` environment variable on the server to use it; a non-empty environment value takes precedence over `password`. If it is unset or empty, the configured password is used. Set `password_env = ""` to disable environment lookup. Direct passwords are stored in plaintext in this server-local file, so limit file access. Resolved environment values are not written back to disk, and credentials are not synchronized to clients. The addon configuration is excluded from backup manifests.

SHA-256 verification is the default. Local archive deletion and remote retention both require SHA-256 verification. Local deletion defaults to `false`; when enabled it removes only the newly created local ZIP after successful remote publication and current-archive integrity verification. FTB creates a temporary local ZIP before publication, so allow enough local disk space for the archive.

## Administrator commands

All commands require Minecraft administrator permission level 3 or the target version's equivalent. Dedicated server console use was runtime-verified. Actual in-game access for administrators and ordinary players has not been runtime-tested.

Remote commands run asynchronously on a dedicated worker. Each server manager admits one unfinished operation; another request receives a busy response. `status` is local and does not contact SMB.

| Command | Purpose |
| --- | --- |
| `/ftbbackupssmb` | Show administrator help |
| `/ftbbackupssmb help` | Show administrator help |
| `/ftbbackupssmb list [page]` | Discover remote archives, 10 entries per page |
| `/ftbbackupssmb info <backup>` | Inspect archive metadata |
| `/ftbbackupssmb verify <backup>` | Verify a managed archive against its recorded SHA-256 and size |
| `/ftbbackupssmb download <backup>` | Download and validate a managed archive |
| `/ftbbackupssmb status` | Show the current administrator operation status |

Examples:

```text
/ftbbackupssmb list
/ftbbackupssmb list 2
/ftbbackupssmb info nightly.zip
/ftbbackupssmb verify nightly.zip
/ftbbackupssmb download "nightly backup.zip"
/ftbbackupssmb status
```

Archive arguments select an exact filename in the configured remote archive directory, not a path. Each list request performs a fresh scan; separate pages are not a stable snapshot if the remote directory changes between requests.

Inventory distinguishes managed, unmanaged, missing, size-mismatched, ambiguous and unknown-ownership entries. It reports when the ownership scan is incomplete. Inventory does not hash archive contents: a matching recorded size is not SHA-256 verification. Unmanaged ZIPs can be discovered and inspected, but trusted verification and verified download require valid, unambiguous ownership metadata.

Ownership records are written as part of enabled remote retention. Backups made while retention is disabled can therefore appear as unmanaged. Discovery does not require retention or automatic deletion to be enabled. Enabling retention later does not adopt older archives; inventory does not create, repair or delete ownership records. Existing unmanaged files are never automatically adopted.

A successful verify command means the bytes read during that operation matched the recorded size and digest. It does not prove ZIP validity, restorability, world startup, permanent integrity, or authenticity against an attacker able to change both the archive and its ownership record.

## Verified downloads and recovery

Downloads are saved to the server-relative `ftbbackupssmb/downloads/` directory. The command accepts only an exact archive filename; it cannot select a destination or replacement filename. The worker creates and validates this dedicated directory. It streams the remote archive once while checking byte count and SHA-256, validates the staged ZIP, then publishes it without replacing an existing file. Local publication requires hard-link support; unsupported filesystems fail conservatively. Ensure sufficient local disk space for both the staged and completed archive. Downloads do not extract files or add entries to FTB's local backup index.

Keep `ftbbackupssmb/downloads/` and its temporary staging files outside custom FTB backup inputs, including `extra_files`; otherwise a custom manifest can include downloaded archives in later backups. The default FTB inputs were checked on all three supported targets and exclude this directory.

For manual recovery, stop the affected server or world, preserve the current destination data, then download the intended remote ZIP. When an ownership record is available under `.ftbbackupssmb/<owner_id>/`, compare the downloaded size and SHA-256 digest with it (`sha256sum` on Linux/macOS or `Get-FileHash -Algorithm SHA256 <file>` in PowerShell). Extract the ZIP safely into a separate offline directory, inspect its contents and copy the required world/server files into the offline destination. Verify the restored files before starting the server or world.

FTB's graphical restoration screen uses its local backup index; an arbitrary manually downloaded ZIP is not automatically discovered there. The GUI can use a ZIP only when an existing valid index entry refers to its local path. Do not fabricate index metadata. Graphical restoration and successful startup of a restored world have not been runtime-verified. Deleting a local ZIP can leave an index entry pointing to an absent file.

## Remote retention and operational limits

Remote retention is disabled by default and independent of FTB's local retention. When enabled, it manages only archives registered under the configured owner in the selected remote directory. Existing unmanaged archives are not adopted. The current backup and newest managed backup are protected; count, age and combined-size limits are not strict SMB share quotas.

Use a distinct owner ID and disjoint archive names for each server sharing a directory; a separate remote directory per Minecraft server is preferable. Multiple server processes managing the same archive namespace concurrently are unsupported. SMB path verification followed by deletion is not atomic.

Administrator operations execute on a dedicated worker. FTB backup publication runs through upstream worker execution on the tested versions. Verification and downloads can delay cooperating publication and retention in the same remote namespace; different namespaces can proceed independently. Coordination is in-process only and does not lock external SMB clients or provide an atomic snapshot against external changes.

Server shutdown rejects new administrator operations and requests interruption of active work, waiting for at most two seconds. A blocked SMB operation may not stop immediately; the worker retains ownership of its connection until it exits. Do not assume immediate cancellation or distributed coordination.

SMB verification cannot protect an archive from later NAS failure, corruption or deletion.

## Build

Run `./gradlew clean build` (Windows: `gradlew.bat clean build`). Each independently distributable NeoForge JAR is written to its target's `platforms/neoforge/mc-<version>/build/libs/` directory.
