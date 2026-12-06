package com.trickshotmlg.ftbbackupssmb.recovery;

import com.trickshotmlg.ftbbackupssmb.backup.ManagedBackup;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupInventoryResult;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupVerificationResult;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupAdministration;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupOperationResult;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupInspection;
import com.trickshotmlg.ftbbackupssmb.integration.SmbAddonSettings;
import com.trickshotmlg.ftbbackupssmb.integration.SmbArchivalWorkflow;
import com.trickshotmlg.ftbbackupssmb.smb.SmbStorage;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/** Synchronous standalone command boundary. Remote operations delegate all storage ownership to the shared service. */
public final class RecoveryCli {
    private static final int MAX_DIAGNOSTICS = 10;
    private final PrintStream out;
    private final PrintStream err;
    private final String version;
    private final Path workingDirectory;
    private final RecoveryConfigurationLoader configurationLoader;
    private final Function<String, String> environment;
    private final SmbArchivalWorkflow.StorageFactory storageFactory;

    public RecoveryCli(PrintStream out, PrintStream err, String version, Path workingDirectory) {
        this(out, err, version, workingDirectory, new RecoveryConfigurationLoader(), System::getenv, SmbStorage::new);
    }

    RecoveryCli(PrintStream out, PrintStream err, String version, Path workingDirectory,
                RecoveryConfigurationLoader configurationLoader, Function<String, String> environment,
                SmbArchivalWorkflow.StorageFactory storageFactory) {
        this.out = Objects.requireNonNull(out);
        this.err = Objects.requireNonNull(err);
        this.version = Objects.requireNonNull(version);
        this.workingDirectory = Objects.requireNonNull(workingDirectory).toAbsolutePath().normalize();
        this.configurationLoader = Objects.requireNonNull(configurationLoader);
        this.environment = Objects.requireNonNull(environment);
        this.storageFactory = Objects.requireNonNull(storageFactory);
    }

    public int execute(String... arguments) {
        RecoveryArguments parsed;
        try { parsed = RecoveryArguments.parse(arguments, workingDirectory); }
        catch (RecoveryArguments.ArgumentException invalid) {
            err.println("Error: " + invalid.getMessage());
            err.println("Run 'ftbbackupssmb-recovery --help' for usage.");
            return RecoveryExitCode.ARGUMENTS_OR_CONFIGURATION.value();
        }

        if (arguments.length == 0 || parsed.help()) {
            printHelp();
            return RecoveryExitCode.SUCCESS.value();
        }
        if (parsed.version()) {
            out.println("ftbbackupssmb-recovery " + version);
            return RecoveryExitCode.SUCCESS.value();
        }

        List<String> command = parsed.positionalArguments();
        if (command.isEmpty()) return argumentFailure("No command was specified.");
        String operation = command.getFirst();
        if (!operation.equals("list") && !operation.equals("info") && !operation.equals("verify")
                && !operation.equals("prepare"))
            return argumentFailure("Unknown command: " + safe(operation, 128));
        if (operation.equals("prepare")) return prepare(parsed, command);
        if ((operation.equals("list") && command.size() != 1)
                || (!operation.equals("list") && command.size() != 2))
            return argumentFailure("Invalid arguments for '" + operation + "'.");

        String filename = operation.equals("list") ? null : command.get(1);
        if (filename != null && !validArchiveFilename(filename))
            return argumentFailure("Archive must be an exact safe ZIP filename (paths and temporary uploads are not accepted).");

        RecoveryConfigurationLoader.LoadedConfiguration loaded;
        try { loaded = configurationLoader.load(parsed.configPath()); }
        catch (RecoveryConfigurationLoader.ConfigurationException invalid) {
            err.println("Configuration error: " + safe(invalid.getMessage(), 512));
            return RecoveryExitCode.ARGUMENTS_OR_CONFIGURATION.value();
        }
        Supplier<SmbAddonSettings> snapshot = loaded::settings;
        RemoteBackupAdministration administration = new RemoteBackupAdministration(snapshot, environment, storageFactory,
                workingDirectory);
        if (operation.equals("list")) return list(administration);
        if (operation.equals("info")) return info(administration, filename);
        return verify(administration, filename);
    }

    private int prepare(RecoveryArguments parsed, List<String> command) {
        if (command.size() < 2) return argumentFailure("The prepare command requires an archive filename.");
        String archive = command.get(1);
        if (!validArchiveFilename(archive))
            return argumentFailure("Archive must be an exact safe ZIP filename (paths and temporary uploads are not accepted).");
        long outputOptions = command.stream().filter("--output-parent"::equals).count();
        if (outputOptions > 1) return argumentFailure("--output-parent may be specified only once.");
        if (outputOptions == 0) return argumentFailure("prepare requires --output-parent <path>.");
        if (command.size() != 4 || !command.get(2).equals("--output-parent"))
            return argumentFailure("Expected: prepare <archive> --output-parent <path>.");

        Path outputParent;
        try {
            Path requested = Path.of(command.get(3));
            outputParent = (requested.isAbsolute() ? requested : workingDirectory.resolve(requested)).toAbsolutePath().normalize();
        } catch (RuntimeException invalidPath) {
            return argumentFailure("The output parent path is invalid.");
        }

        RecoveryConfigurationLoader.LoadedConfiguration loaded;
        try { loaded = configurationLoader.load(parsed.configPath()); }
        catch (RecoveryConfigurationLoader.ConfigurationException invalid) {
            err.println("Configuration error: " + safe(invalid.getMessage(), 512));
            return RecoveryExitCode.ARGUMENTS_OR_CONFIGURATION.value();
        }
        Supplier<SmbAddonSettings> snapshot = loaded::settings;
        RecoveryPreparationService service = new RecoveryPreparationService(
                staging -> new RemoteBackupAdministration(snapshot, environment, storageFactory, staging), version);
        Path defaultConfig = workingDirectory.resolve("config").resolve("ftbbackupssmb.toml").normalize();
        Optional<Path> knownServerRoot = loaded.path().equals(defaultConfig) ? Optional.of(workingDirectory) : Optional.empty();
        try {
            RecoveryPreparationService.PreparedRecovery prepared = service.prepare(archive, outputParent, knownServerRoot);
            out.println("Recovery preparation completed successfully.");
            out.println("Source archive: " + safe(prepared.archiveFilename(), 200));
            out.println("Verified archive bytes: " + prepared.verifiedArchiveBytes());
            out.println("Verified SHA-256: " + prepared.verifiedSha256());
            out.println("Recovery directory: " + safe(prepared.recoveryDirectory().toString(), 512));
            out.println("Extracted contents: " + safe(prepared.contentsDirectory().toString(), 512));
            printStructuralInspection(prepared.structuralInspection());
            out.println("Completion marker: READY (application-level preparation complete)");
            out.println("World loadability: not tested");
            out.println("Activation: not performed. Inspect the complete contents and stop Minecraft before any manual activation.");
            out.println("Disk-space preflight is an estimate; later extraction failures remain possible.");
            out.println("Keep recovery output outside Minecraft server and backup inputs; no existing installation files were changed.");
            return RecoveryExitCode.SUCCESS.value();
        } catch (RecoveryPreparationService.PreparationException failure) {
            err.println("Preparation error: " + safe(failure.getMessage(), 512));
            failure.cleanupWarning().ifPresent(warning -> err.println("Cleanup warning: " + safe(warning, 512)));
            return failure.cleanupWarning().isPresent() ? RecoveryExitCode.CLEANUP_FAILURE.value() : failure.exitCode().value();
        }
    }

    private int list(RemoteBackupAdministration administration) {
        RemoteBackupOperationResult<RemoteBackupInventoryResult> result = administration.execute(RemoteBackupAdministration.inventory());
        int exit = printOperationFailure(result);
        result.value().ifPresent(inventory -> {
            out.println("Remote inventory: " + (inventory.complete() ? "complete" : "INCOMPLETE")
                    + " (" + inventory.entries().size() + " entries)");
            if (!inventory.complete()) out.println("Warning: inventory results may be partial; this scan did not complete successfully.");
            if (inventory.entries().isEmpty()) out.println("No backup ZIP archives found.");
            for (var entry : inventory.entries()) {
                String filename = filename(entry.path().toString());
                String observed = entry.remoteMetadata().map(metadata -> size(metadata.size())).orElse("unavailable");
                String owner = entry.ownership().map(record -> record.ownerId()).orElse("none");
                out.println("- " + filename + " | observed=" + observed + " | owner=" + owner
                        + " | status=" + status(entry.status()) + " | integrity=not SHA-256 verified");
            }
            printDiagnostics(inventory.diagnostics());
        });
        if (result.value().isPresent() && !result.value().orElseThrow().complete())
            exit = incompleteInventoryExit(result.value().orElseThrow());
        return operationExit(result, exit);
    }

    private int info(RemoteBackupAdministration administration, String requested) {
        RemoteBackupOperationResult<RemoteBackupInspection> result = administration.execute(RemoteBackupAdministration.inspect(requested));
        int exit = printOperationFailure(result);
        result.value().ifPresent(inspection -> {
            if (!inspection.inventoryComplete()) out.println("Warning: inventory is INCOMPLETE; ownership conclusions may be partial.");
            if (inspection.entry().isEmpty()) {
                out.println("Archive: " + filename(requested));
                out.println("Status: not present in the scanned inventory");
                printDiagnostics(inspection.diagnostics());
                return;
            }
            var entry = inspection.entry().orElseThrow();
            out.println("Archive: " + filename(entry.path().toString()));
            out.println("Observed remote size: " + entry.remoteMetadata().map(metadata -> size(metadata.size())).orElse("unavailable"));
            out.println("Remote filesystem modified: " + entry.filesystemModifiedAt().map(Object::toString).map(RecoveryCli::safeTimestamp).orElse("unavailable"));
            out.println("Metadata consistency: " + status(entry.status()));
            out.println("Content integrity: not checked (inspection does not hash archive contents)");
            if (entry.ownership().isPresent()) {
                var record = entry.ownership().orElseThrow();
                out.println("Recorded size: " + size(record.size()));
                out.println("Owner: " + safe(record.ownerId(), 64));
                out.println("Recorded completion: " + safeTimestamp(record.completedAt().toString()));
                out.println("Recorded SHA-256: " + record.sha256() + " (recorded, not verified)");
            } else {
                out.println("Ownership: " + (entry.status() == com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry.Status.UNMANAGED
                        ? "unmanaged; no trusted record" : status(entry.status())));
                out.println("Recorded size, owner, completion and SHA-256: unavailable");
            }
            printDiagnostics(inspection.diagnostics());
        });
        if (result.value().isPresent()) {
            RemoteBackupInspection inspection = result.value().orElseThrow();
            if (!inspection.inventoryComplete()) return operationExit(result, incompleteInventoryExit(inspection));
            if (inspection.entry().isEmpty()) return operationExit(result, RecoveryExitCode.SELECTION_OR_OWNERSHIP_FAILURE.value());
            var status = inspection.entry().orElseThrow().status();
            if (status == com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry.Status.MISSING_ARCHIVE
                    || status == com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry.Status.AMBIGUOUS_IDENTITY
                    || status == com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry.Status.OWNERSHIP_UNKNOWN
                    || status == com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry.Status.INAPPROPRIATE_TARGET)
                return operationExit(result, RecoveryExitCode.SELECTION_OR_OWNERSHIP_FAILURE.value());
            if (status == com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry.Status.ARCHIVE_METADATA_UNAVAILABLE)
                return operationExit(result, RecoveryExitCode.STORAGE_FAILURE.value());
        }
        return operationExit(result, exit);
    }

    private int verify(RemoteBackupAdministration administration, String requested) {
        RemoteBackupOperationResult<RemoteBackupVerificationResult> result = administration.execute(RemoteBackupAdministration.verify(requested));
        int exit = printOperationFailure(result);
        result.value().ifPresent(verification -> {
            out.println("Archive: " + filename(verification.archive().toString()));
            out.println("Expected bytes: " + optionalSize(verification.expectedSizeBytes()));
            out.println("Actual streamed bytes: " + optionalSize(verification.actualStreamedSizeBytes()));
            out.println("Expected SHA-256: " + verification.expectedSha256().orElse("unavailable"));
            out.println("Actual SHA-256: " + verification.actualSha256().orElse("unavailable"));
            out.println("Verification: " + verificationStatus(verification.status()));
            if (verification.status() == RemoteBackupVerificationResult.Status.VERIFIED)
                out.println("The bytes read matched the recorded size and SHA-256; ZIP validity and restorability were not checked.");
            else if (verification.status() == RemoteBackupVerificationResult.Status.VERIFICATION_FAILED)
                err.println("Verification could not complete because of a storage failure.");
        });
        if (result.value().isPresent()) {
            RemoteBackupVerificationResult verification = result.value().orElseThrow();
            if (verification.status() == RemoteBackupVerificationResult.Status.VERIFIED) return operationExit(result, exit);
            if (verification.status() == RemoteBackupVerificationResult.Status.DIGEST_MISMATCH
                    || verification.status() == RemoteBackupVerificationResult.Status.SIZE_MISMATCH)
                return operationExit(result, RecoveryExitCode.INTEGRITY_OR_ARCHIVE_FAILURE.value());
            if (verification.status() == RemoteBackupVerificationResult.Status.VERIFICATION_FAILED)
                return operationExit(result, verification.storageFailure().filter(kind -> kind == com.trickshotmlg.ftbbackupssmb.storage.StorageException.Kind.AUTHENTICATION_FAILED)
                        .isPresent() ? RecoveryExitCode.CREDENTIALS_OR_AUTHENTICATION.value() : RecoveryExitCode.STORAGE_FAILURE.value());
            if (verification.status() == RemoteBackupVerificationResult.Status.INVALID_SELECTION)
                return operationExit(result, RecoveryExitCode.SELECTION_OR_OWNERSHIP_FAILURE.value());
            return operationExit(result, RecoveryExitCode.SELECTION_OR_OWNERSHIP_FAILURE.value());
        }
        return operationExit(result, exit);
    }

    private int printOperationFailure(RemoteBackupOperationResult<?> result) {
        result.failure().ifPresent(failure -> err.println("Operation error: " + safe(failure.message(), 512)));
        result.closeFailure().ifPresent(failure -> err.println("Cleanup warning: " + safe(failure.message(), 512)));
        return result.failure().map(RecoveryCli::failureExit).orElse(RecoveryExitCode.SUCCESS.value());
    }

    private int operationExit(RemoteBackupOperationResult<?> result, int domainExit) {
        if (result.closeFailure().isPresent()) return RecoveryExitCode.CLEANUP_FAILURE.value();
        if (result.outcome() == RemoteBackupOperationResult.Outcome.DOMAIN_UNSUCCESSFUL && domainExit == 0)
            return RecoveryExitCode.STORAGE_FAILURE.value();
        return domainExit;
    }

    private static int failureExit(RemoteBackupOperationResult.Failure failure) {
        if (failure.storageKind().filter(kind -> kind == com.trickshotmlg.ftbbackupssmb.storage.StorageException.Kind.AUTHENTICATION_FAILED)
                .isPresent()) return RecoveryExitCode.CREDENTIALS_OR_AUTHENTICATION.value();
        return switch (failure.kind()) {
            case MISSING_CREDENTIALS, AUTHENTICATION_FAILED -> RecoveryExitCode.CREDENTIALS_OR_AUTHENTICATION.value();
            case INVALID_CONFIGURATION, INVALID_SELECTION -> RecoveryExitCode.ARGUMENTS_OR_CONFIGURATION.value();
            case ARCHIVE_NOT_FOUND -> RecoveryExitCode.SELECTION_OR_OWNERSHIP_FAILURE.value();
            case STORAGE_CLOSE_FAILED -> RecoveryExitCode.CLEANUP_FAILURE.value();
            case STORAGE_CREATION_FAILED, STORAGE_OPERATION_FAILED, UNEXPECTED -> RecoveryExitCode.STORAGE_FAILURE.value();
        };
    }

    private static int incompleteInventoryExit(RemoteBackupInventoryResult inventory) {
        boolean authenticationFailure = inventory.diagnostics().stream().flatMap(diagnostic -> diagnostic.storageFailure().stream())
                .anyMatch(kind -> kind == com.trickshotmlg.ftbbackupssmb.storage.StorageException.Kind.AUTHENTICATION_FAILED);
        return authenticationFailure ? RecoveryExitCode.CREDENTIALS_OR_AUTHENTICATION.value()
                : RecoveryExitCode.STORAGE_FAILURE.value();
    }

    private static int incompleteInventoryExit(RemoteBackupInspection inspection) {
        boolean authenticationFailure = inspection.diagnostics().stream().flatMap(diagnostic -> diagnostic.storageFailure().stream())
                .anyMatch(kind -> kind == com.trickshotmlg.ftbbackupssmb.storage.StorageException.Kind.AUTHENTICATION_FAILED);
        return authenticationFailure ? RecoveryExitCode.CREDENTIALS_OR_AUTHENTICATION.value()
                : RecoveryExitCode.STORAGE_FAILURE.value();
    }

    private void printDiagnostics(List<RemoteBackupInventoryResult.Diagnostic> diagnostics) {
        if (diagnostics.isEmpty()) return;
        out.println("Inventory diagnostics (" + diagnostics.size() + "): ");
        int shown = 0;
        for (var diagnostic : diagnostics) {
            if (shown++ >= MAX_DIAGNOSTICS) break;
            String path = diagnostic.path().map(value -> " [" + filename(value.toString()) + "]").orElse("");
            out.println("  - " + diagnosticLabel(diagnostic.code()) + path);
        }
        if (diagnostics.size() > MAX_DIAGNOSTICS) out.println("  - " + (diagnostics.size() - MAX_DIAGNOSTICS) + " additional diagnostics omitted");
    }

    private void printStructuralInspection(RecoveryStructureInspector.Inspection inspection) {
        out.println("Structural inspection: " + switch (inspection.outcome()) {
            case SINGLE_CANDIDATE -> "one structural world-root candidate (not validated)";
            case MULTIPLE_CANDIDATES -> "multiple structural world-root candidates (none selected)";
            case NO_CANDIDATE -> "no recognizable world-root candidate";
            case INSPECTION_INCOMPLETE -> "incomplete; inspect the recovered tree manually";
        });
        out.println("World-root candidates:");
        if (inspection.candidatePaths().isEmpty()) out.println("  (none detected)");
        for (String candidate : inspection.candidatePaths())
            out.println("  " + safe(candidate.equals(".") ? "./" : candidate + "/", 256));
        if (inspection.candidatePathsTruncated())
            out.println("  ... " + (inspection.candidateCount() - inspection.candidatePaths().size()) + " more candidate paths omitted");

        out.println("Additional recovered contents (top-level entries outside candidate-containing directories):");
        if (inspection.additionalTopLevelContents().isEmpty()) out.println("  (none identified)");
        for (String entry : inspection.additionalTopLevelContents()) out.println("  " + safe(entry, 256));
        if (inspection.additionalContentsTruncated())
            out.println("  ... " + (inspection.additionalTopLevelCount() - inspection.additionalTopLevelContents().size()) + " more entries omitted");
        out.println("These paths are not attributed to a specific archive source such as FTB extra_files.");
        if (!inspection.inspectionComplete())
            out.println("Structural scan visited at most " + inspection.inspectedEntries() + " entries and was bounded; results may be incomplete.");
    }

    private void printHelp() {
        out.println("Usage: ftbbackupssmb-recovery [--config <path>] <command>");
        out.println();
        out.println("Commands:");
        out.println("  list                  List remote ZIP archives and ownership consistency.");
        out.println("  info <archive>        Inspect one exact remote archive without hashing it.");
        out.println("  verify <archive>      Stream and compare a managed archive's size and SHA-256.");
        out.println("  prepare <archive> --output-parent <path>");
        out.println("                        Verify and extract a managed archive into a new isolated directory; inspect candidate world roots.");
        out.println("  --help, -h            Show this help.");
        out.println("  --version             Show the application version.");
        out.println("  --config <path>       Select an addon's config/ftbbackupssmb.toml file.");
        out.println();
        out.println("Quote archive filenames containing spaces. Verification checks bytes against the recorded ownership metadata;");
        out.println("it does not validate ZIP contents or establish authenticity.");
        out.println("prepare does not activate or modify a Minecraft world; choose an output parent outside server and backup inputs.");
    }

    private int argumentFailure(String message) {
        err.println("Error: " + safe(message, 256));
        err.println("Run 'ftbbackupssmb-recovery --help' for usage.");
        return RecoveryExitCode.ARGUMENTS_OR_CONFIGURATION.value();
    }

    private static boolean validArchiveFilename(String filename) {
        try {
            RemotePath path = RemotePath.of(filename);
            if (path.segments().size() != 1 || !path.toString().equals(filename)
                    || !filename.toLowerCase(Locale.ROOT).endsWith(".zip") || filename.endsWith(".part")) return false;
            ManagedBackup.validateArchivePath(path);
            return true;
        } catch (IllegalArgumentException unsafe) { return false; }
    }

    private static String status(com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry.Status status) {
        return switch (status) {
            case MANAGED_SIZE_MATCH -> "managed; recorded size matches observed size (not SHA-256 verified)";
            case MANAGED_SIZE_MISMATCH -> "managed; recorded size differs from observed size";
            case MANAGED_SIZE_UNKNOWN -> "managed; observed size unavailable";
            case ARCHIVE_METADATA_UNAVAILABLE -> "archive metadata unavailable";
            case INAPPROPRIATE_TARGET -> "path is not a regular archive target";
            case MISSING_ARCHIVE -> "missing archive";
            case UNMANAGED -> "unmanaged archive";
            case OWNERSHIP_UNKNOWN -> "ownership unknown because inventory is incomplete";
            case AMBIGUOUS_IDENTITY -> "ambiguous ownership or filename identity";
        };
    }

    private static String verificationStatus(RemoteBackupVerificationResult.Status status) {
        return switch (status) {
            case VERIFIED -> "verified: byte count and SHA-256 match";
            case DIGEST_MISMATCH -> "failed: SHA-256 digest mismatch";
            case SIZE_MISMATCH -> "failed: streamed byte count mismatch";
            case ARCHIVE_MISSING -> "failed: archive is missing";
            case UNMANAGED_ARCHIVE -> "rejected: archive is unmanaged";
            case OWNERSHIP_UNAVAILABLE -> "rejected: valid ownership metadata is unavailable";
            case AMBIGUOUS_IDENTITY -> "rejected: archive identity or ownership is ambiguous";
            case INVALID_SELECTION -> "rejected: archive selection is invalid";
            case VERIFICATION_FAILED -> "failed: storage operation did not complete";
        };
    }

    private static String diagnosticLabel(RemoteBackupInventoryResult.Diagnostic.Code code) {
        return switch (code) {
            case STORAGE_FAILURE -> "storage read failed";
            case INVALID_OWNER_COLLECTION -> "invalid owner collection";
            case INVALID_METADATA -> "invalid ownership metadata";
            case UNSUPPORTED_METADATA_VERSION -> "unsupported ownership metadata version";
            case CONFLICTING_OWNERSHIP -> "conflicting ownership records";
            case AMBIGUOUS_ARCHIVE_IDENTITY -> "ambiguous archive identity";
            case MISSING_ARCHIVE -> "ownership record references a missing archive";
            case ARCHIVE_SIZE_MISMATCH -> "recorded and observed sizes differ";
            case UNSAFE_ARCHIVE_NAME -> "unsafe archive name excluded";
            case INAPPROPRIATE_TARGET -> "archive path is not a regular file";
        };
    }

    private static String filename(String value) { return safe(value, 200); }
    private static String safeTimestamp(String value) { return safe(value, 64); }
    private static String optionalSize(java.util.OptionalLong size) { return size.isPresent() ? size(size.getAsLong()) : "unavailable"; }
    private static String size(long value) { return value < 0 ? "unavailable" : value + " bytes"; }
    private static String safe(String value, int maxLength) {
        StringBuilder safe = new StringBuilder();
        value.codePoints().filter(codePoint -> !Character.isISOControl(codePoint))
                .limit(maxLength).forEach(safe::appendCodePoint);
        return safe.toString();
    }
}
