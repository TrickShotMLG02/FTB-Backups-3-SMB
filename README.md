# FTBBackupsSMB

FTBBackupsSMB is an unofficial addon for FTB Backups 3. It adds native SMB2/SMB3 backup storage without an operating-system SMB mount. By default, FTB creates a local ZIP that the addon verifies and publishes to an SMB share; an opt-in remote-only mode streams ZIP creation directly to SMB. The project is licensed under [Apache-2.0](LICENSE); bundled dependencies retain their own licenses and notices.

## Compatibility

Install the matching NeoForge, FTB Backups 3, FTB Library and Architectury dependencies for the selected target. Install the addon on the server. It is also required in a client installation that uses FTB's graphical restoration screen, though graphical restoration has not been runtime-verified.

| Minecraft | Java | NeoForge | FTB Backups 3 | FTB Library | Notes |
| --- | ---: | --- | --- | --- | --- |
| 1.21.1 | 21 | 21.1.172 | 21.1.5 | 2101.1.31 | Verified; Architectury 13.0.6 |
| 1.21.11 | 21 | 21.11.48 | 21.11.0 | 2111.1.0 | Experimental; beta FTB dependencies; Architectury 19.0.1 |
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
password = ""

[connection]
connect_timeout_seconds = 10
socket_timeout_seconds = 60
require_signing = true
require_encryption = false

```

Set the `FTB_SMB_PASSWORD` environment variable on the server to use it; a non-empty environment value takes precedence over `password`. If it is unset or empty, the configured password is used. Set `password_env = ""` to disable environment lookup. Direct passwords are stored in plaintext in this server-local file, so limit file access. Resolved environment values are not written back to disk, and credentials are not synchronized to clients. The addon configuration is excluded from backup manifests.

SHA-256 verification is the default. Managed ownership registration requires SHA-256 verification; active retention also requires SHA-256 and at least one enabled retention limit. Ownership is independent from retention: `ownership.enabled = true` registers backups so inventory, verification, downloads and missing-local-archive restoration can use them, while `retention.enabled = false` leaves older remote archives untouched.

`backup.creation_mode` selects how FTBBackupsSMB creates the archive. `LOCAL_FIRST` is the backward-compatible default: the complete local ZIP is created before it is published to SMB. `REMOTE_ONLY` streams ZIP creation directly to SMB and requires `backup.verification = "SHA256"`, enabled managed ownership, and one valid effective owner ID. Remote retention remains optional. `backup.delete_local_after_upload` has no effect in `REMOTE_ONLY`, because the mode never creates an assigned local ZIP; the addon reports this if the option is enabled.

`ownership.owner_id` is the preferred stable owner ID. When it is empty, `retention.owner_id` is the legacy fallback. Existing installations with `retention.enabled = true` and only `retention.owner_id` continue to register ownership and apply retention. If both IDs are set while ownership is active, they must canonicalize to the same owner. Changing an owner ID does not migrate or adopt existing ownership records; keep it stable for the archive namespace.

The ownership record format has not changed, so existing managed records from v0.1.x through v0.3.x require no metadata migration. Existing archives remain subject to current ZIP validation and extraction limits; older archives that exceed those limits may not be recoverable through the addon's tools.

Local archive deletion defaults to `false`. In `LOCAL_FIRST`, when enabled, the addon removes only the newly created local ZIP after SHA-256 verified publication, confirmed ownership registration, successful storage closure and current-backup safety checks. If both ownership and retention are disabled, the remote archive remains unmanaged and the local ZIP is kept with a warning; enable ownership to allow safe deletion without enabling automatic retention. This is an intentional safety change from v0.3.x. Disabling retention does not remove existing ownership metadata or delete older remote archives.

The following mode settings are combined with the `[smb]` and `[connection]` sections above. The first is also the default when `backup.creation_mode` is omitted.

**Ordinary local-first backup; keep the local archive, do not register ownership or prune remote backups:**

```toml
[backup]
creation_mode = "LOCAL_FIRST"
verification = "SHA256"
delete_local_after_upload = false

[ownership]
enabled = false
owner_id = ""

[retention]
enabled = false
owner_id = ""
max_backups = 20
max_age_days = 0
max_total_size_gib = 0
```

**Managed local-first backup without automatic remote retention:**

```toml
[backup]
creation_mode = "LOCAL_FIRST"
verification = "SHA256"
delete_local_after_upload = false

[ownership]
enabled = true
owner_id = "survival"

[retention]
enabled = false
owner_id = ""
max_backups = 0
max_age_days = 0
max_total_size_gib = 0
```

**Managed local-first backup with safe local deletion and no remote retention:**

```toml
[backup]
creation_mode = "LOCAL_FIRST"
verification = "SHA256"
delete_local_after_upload = true

[ownership]
enabled = true
owner_id = "survival"

[retention]
enabled = false
owner_id = ""
max_backups = 0
max_age_days = 0
max_total_size_gib = 0
```

**Remote-only backup without automatic remote retention:**

```toml
[backup]
creation_mode = "REMOTE_ONLY"
verification = "SHA256"
delete_local_after_upload = false

[ownership]
enabled = true
owner_id = "survival"

[retention]
enabled = false
owner_id = ""
max_backups = 0
max_age_days = 0
max_total_size_gib = 0
```

**Remote-only backup with automatic remote retention:**

```toml
[backup]
creation_mode = "REMOTE_ONLY"
verification = "SHA256"
delete_local_after_upload = false

[ownership]
enabled = true
owner_id = "survival"

[retention]
enabled = true
owner_id = ""
max_backups = 20
max_age_days = 0
max_total_size_gib = 0
```

In `REMOTE_ONLY`, no complete local ZIP or archive-sized local temporary file is created by the addon. Files are read and compressed as they stream to an operation-owned remote staging archive, which is verified and finalized before ownership registration. The mode still needs ordinary local storage for Minecraft, source files, FTB's own operation and temporary filesystem requirements; it does not eliminate every local disk-space requirement. FTB performs its own local cleanup and retention processing before invoking the archival plugin, and the addon cannot bypass those upstream steps. FTB index persistence occurs after the callback and is not guaranteed by callback success.

New archives use the same recovery-compatible limits as the addon's ZIP validator and extractor: at most 1,000,000 actual ZIP entries, 100 GiB of uncompressed data per file, and 500 GiB of total uncompressed file data. Explicit directory entries count; implicit parent directories do not. File and total limits are checked against bytes actually read while streaming, independently of the compressed ZIP size. Both FTB creation modes enforce these limits. Generic ZIP creation also applies these defaults unless its caller supplies explicit alternative limits. Remote-only creation fails before final publication on a limit violation, cleans its operation-owned staging where possible, and does not register ownership or invoke retention. Existing remote archives are left untouched. A local-first archive that cannot be created within the limits is not finalized or published; when replicating an already-created local archive, validation failure preserves that local source.

SHA-256 confirms the streamed remote bytes match the completed ZIP output; it does not independently validate ZIP structure or Minecraft loadability. Matching these creation limits makes new archives compatible with the addon's own entry-count and uncompressed-size checks, but does not guarantee sufficient local restoration disk space, destination-filesystem compatibility, a consistent snapshot if source files change during backup, or a loadable world. It also does not provide transactional restoration or activation.

Remote-only creation rejects an occupied or inaccessible FTB-assigned local ZIP path and never writes a placeholder there. If remote publication succeeds but ownership registration or a later required integrity check fails, the callback fails and the finalized remote archive is preserved; its ownership state may be uncertain and administrators may need to inspect it manually. The mode does not delete or adopt such an archive. Confirmed managed remote-only backups use the existing inventory, verification, download and missing-local-archive restoration workflows. Namespace coordination is limited to this addon process; other servers and external SMB writers are not locked.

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

Ownership records are written when `ownership.enabled = true`; legacy `retention.enabled = true` also enables ownership registration. Backups made with both disabled are unmanaged. Discovery does not require retention or automatic deletion to be enabled. Enabling ownership or retention later does not adopt older archives; inventory does not create, repair or delete ownership records. Existing unmanaged files are never automatically adopted.

A successful verify command means the bytes read during that operation matched the recorded size and digest. It does not prove ZIP validity, restorability, world startup, permanent integrity, or authenticity against an attacker able to change both the archive and its ownership record.

## Verified downloads and recovery

Downloads are saved to the server-relative `ftbbackupssmb/downloads/` directory. The command accepts only an exact archive filename; it cannot select a destination or replacement filename. The worker creates and validates this dedicated directory. It streams the remote archive once while checking byte count and SHA-256, validates the staged ZIP, then publishes it without replacing an existing file. Local publication requires hard-link support; unsupported filesystems fail conservatively. Ensure sufficient local disk space for both the staged and completed archive. Downloads do not extract files or add entries to FTB's local backup index.

Keep `ftbbackupssmb/downloads/` and its temporary staging files outside custom FTB backup inputs, including `extra_files`; otherwise a custom manifest can include downloaded archives in later backups. The default FTB inputs were checked on all three supported targets and exclude this directory.

### Native FTB restoration

When an indexed local archive is missing, FTBBackupsSMB can retrieve its exact filename through FTB's existing singleplayer restoration workflow. The FTB backup-index entry must already exist, and the configured remote namespace must contain that exact archive with valid, unambiguous managed ownership metadata. The addon verifies recorded size and SHA-256 and validates the ZIP before extraction; it closes remote storage before extraction and cleans its temporary archive afterward. Existing valid local archives continue to work without SMB access. A corrupt or inaccessible local archive does not trigger remote fallback. Retention need not remain enabled when valid ownership metadata already exists.

The client performing graphical restoration needs its own compatible SMB configuration and credentials. NeoForge COMMON configuration is not synchronized from the dedicated server. Actual world recovery was verified by invoking each packaged archival adapter; the graphical FTB restoration screen itself was not directly runtime-tested.

This uses FTB's existing overlay extraction: archive files may overwrite destination files, files absent from the archive remain, and a failed extraction can leave partial changes. It is not transactional and provides no automatic rollback. Preserve important world data before restoration. Exact-name lookup cannot prove historical identity with the original FTB index record; avoid reusing archive filenames for unrelated backups. Changing the remote namespace can invalidate assumptions about indexed backups. Unmanaged archives are not automatically adopted. External filesystem changes can race local safety checks. Dedicated-server startup restoration and live world replacement are not supported.

### Standalone recovery distribution

The release includes `ftbbackupssmb-recovery-0.4.0.zip`, a separate Java 21+ application. It does not require Minecraft, NeoForge or FTB Backups 3. Extract the entire ZIP and preserve its `bin/` and `lib/` layout; do not put it in `mods/`. Run the generated launcher from a working directory containing `config/ftbbackupssmb.toml`, or select another configuration with `--config <path>`. The default path is relative to the process working directory.

Windows examples:

```powershell
.\bin\ftbbackupssmb-recovery.bat --version
.\bin\ftbbackupssmb-recovery.bat --config "D:\Minecraft Server\config\ftbbackupssmb.toml" list
.\bin\ftbbackupssmb-recovery.bat --config "D:\Minecraft Server\config\ftbbackupssmb.toml" info "nightly backup.zip"
.\bin\ftbbackupssmb-recovery.bat --config "D:\Minecraft Server\config\ftbbackupssmb.toml" verify "nightly backup.zip"
.\bin\ftbbackupssmb-recovery.bat --config "D:\Minecraft Server\config\ftbbackupssmb.toml" prepare "nightly backup.zip" --output-parent "D:\Offline Recovery"
```

Linux examples:

```sh
./bin/ftbbackupssmb-recovery --version
./bin/ftbbackupssmb-recovery --config "/srv/minecraft/config/ftbbackupssmb.toml" list
./bin/ftbbackupssmb-recovery --config "/srv/minecraft/config/ftbbackupssmb.toml" info "nightly backup.zip"
./bin/ftbbackupssmb-recovery --config "/srv/minecraft/config/ftbbackupssmb.toml" verify "nightly backup.zip"
./bin/ftbbackupssmb-recovery --config "/srv/minecraft/config/ftbbackupssmb.toml" prepare "nightly backup.zip" --output-parent "/srv/offline recovery"
```

The application reuses addon configuration. A non-empty value from the configured `password_env` variable takes precedence over the direct `password`; an unset or empty environment value falls back to the configured password. Never pass passwords as command-line arguments.

`list` shows fresh inventory; matching recorded size does not establish SHA-256 integrity. `info` inspects metadata without hashing. Unmanaged archives may be inspected but cannot be verified or prepared as managed recoveries. `verify` checks streamed size and SHA-256 against valid managed ownership; it does not establish ZIP validity or restorability. `prepare` performs verified retrieval, ZIP validation and secure extraction.

Exit codes: `0` success; `2` argument/configuration; `3` credentials/authentication; `4` storage/inventory; `5` selection/ownership; `6` integrity/ZIP validation; `7` local preparation/extraction; `8` cleanup failure.

### Prepared recovery and manual offline activation

Preparation creates a new unique directory under the existing output parent:

```text
<output-parent>/
    <unique-recovery-directory>/
        contents/
        recovery-manifest.json
        READY
```

Choose a trusted, existing output parent outside the server directory and backup inputs. The utility does not overwrite existing recovery directories or modify existing server files. It extracts all supported archive entries and relative paths, including custom extra files; utility metadata remains outside `contents/`. The temporary downloaded ZIP is removed after successful preparation. The v2 manifest records source and preparation metadata and structural inspection results.

`READY` means application-level preparation completed. It is not a power-loss durability guarantee, proof of authenticity after external changes, proof of world loadability or identity, authorization to replace a world, or proof that the server is stopped. Treat a directory without `READY` as incomplete. Recovered archive contents themselves may include sensitive files.

Structural candidates are directories containing a regular `level.dat`, reported relative to `contents/`; symbolic links are not followed and Minecraft NBT is not parsed. Inspection is limited to 250,000 filesystem entries and reports at most 32 candidates. Results can be incomplete. Multiple or absent candidates do not fail preparation. Additional contents are summarized by bounded top-level entries, not exhaustively classified. Structural detection does not prove Minecraft can load the world.

For manual activation:

1. Prepare the intended managed archive and confirm `READY`.
2. Inspect the manifest and complete extracted contents; identify the intended world directory rather than assuming it is named `world`.
3. Check the server's configured `level-name` and stop Minecraft completely. Prevent watchdogs, services, containers and scheduled tasks from restarting it.
4. Preserve the existing world in a separate, nonconflicting location.
5. Copy the intended recovered world directory into the expected world location. Do not overlay it onto the old world.
6. Review additional recovered files individually. Do not automatically replace server configuration.
7. Start Minecraft and verify world contents and server behavior. Keep the previous world until recovery is confirmed.

Activation is manual and is not performed by the utility. If copying or startup fails, keep both copies, stop the server, inspect the failure, and restore the preserved prior world only through a deliberate offline file operation. These filesystem operations are not transactional or crash-safe and have no automatic rollback.

FTB's graphical restoration screen uses its local backup index; an arbitrary manually downloaded ZIP is not automatically discovered there. The GUI can use a ZIP only when an existing valid index entry refers to its local path. Do not fabricate index metadata. The graphical restoration screen itself has not been runtime-verified. Packaged adapter recovery and successful startup of restored worlds have been verified on all three supported targets. Deleting a local ZIP can leave an index entry pointing to an absent file.

## Remote retention and operational limits

Remote retention is disabled by default and independent of FTB's local retention. When enabled, it manages only archives registered under the configured owner in the selected remote directory. Existing unmanaged archives are not adopted. The current backup and newest managed backup are protected; count, age and combined-size limits are not strict SMB share quotas.

Remote pruning does not modify FTB's local backup index. An index entry can therefore remain after remote retention removes its archive; exact remote lookup reports that archive as missing. Callback success also does not guarantee durable FTB index persistence.

Use a distinct owner ID and disjoint archive names for each server sharing a directory; a separate remote directory per Minecraft server is preferable. Multiple server processes managing the same archive namespace concurrently are unsupported. SMB path verification followed by deletion is not atomic.

Administrator operations execute on a dedicated worker. FTB backup publication runs through upstream worker execution on the tested versions. Verification and downloads can delay cooperating publication and retention in the same remote namespace; different namespaces can proceed independently. Coordination is in-process only and does not lock external SMB clients or provide an atomic snapshot against external changes.

Server shutdown rejects new administrator operations and requests interruption of active work, waiting for at most two seconds. A blocked SMB operation may not stop immediately; the worker retains ownership of its connection until it exits. Do not assume immediate cancellation or distributed coordination.

SMB verification cannot protect an archive from later NAS failure, corruption or deletion.

## Build

Run `./gradlew clean build` (Windows: `gradlew.bat clean build`). Each independently distributable NeoForge JAR is written to its target's `platforms/neoforge/mc-<version>/build/libs/` directory.
