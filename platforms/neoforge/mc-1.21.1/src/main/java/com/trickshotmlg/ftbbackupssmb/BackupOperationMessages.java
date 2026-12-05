package com.trickshotmlg.ftbbackupssmb;

import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupVerificationResult;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupDownloadResult;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupInspection;

import java.util.ArrayList;
import java.util.List;

/** Literal-safe text formatting for administrator inspection and verification results. */
final class BackupOperationMessages {
    private BackupOperationMessages() { }

    static List<String> inspection(RemoteBackupInspection inspection) {
        List<String> lines = new ArrayList<>();
        if (inspection.entry().isEmpty()) {
            lines.add(inspection.inventoryComplete() ? "Archive not found" : "Archive not found; ownership inventory is incomplete");
        } else {
            RemoteBackupEntry entry = inspection.entry().orElseThrow();
            lines.add("Filename: " + sanitize(entry.path().segments().getLast()));
            lines.add("Observed remote size: " + entry.remoteMetadata()
                    .filter(metadata -> !metadata.directory() && metadata.size() >= 0)
                    .map(metadata -> metadata.size() + " B").orElse("unavailable"));
            lines.add("Metadata consistency: " + consistency(entry.status()));
            lines.add("Content integrity: not verified");
            entry.ownership().ifPresent(record -> {
                lines.add("Recorded size: " + record.size() + " B");
                lines.add("Owner: " + sanitize(record.ownerId()));
                lines.add("Recorded completion: " + record.completedAt());
                lines.add("Recorded SHA-256: " + record.sha256());
            });
            entry.filesystemModifiedAt().ifPresent(time -> lines.add("Remote filesystem modified: " + time));
        }
        if (!inspection.inventoryComplete()) lines.add("Warning: inventory is incomplete; ownership could not be fully established");
        inspection.diagnostics().stream().limit(3).map(diagnostic -> sanitize(diagnostic.message()))
                .forEach(message -> lines.add("Diagnostic: " + message));
        return List.copyOf(lines);
    }

    static List<String> verification(RemoteBackupVerificationResult result) {
        List<String> lines = new ArrayList<>();
        lines.add("Verification: " + switch (result.status()) {
            case VERIFIED -> "SHA-256 and byte count verified";
            case DIGEST_MISMATCH -> "SHA-256 mismatch";
            case SIZE_MISMATCH -> "size mismatch";
            case ARCHIVE_MISSING -> "archive missing";
            case UNMANAGED_ARCHIVE -> "unmanaged archive; no trusted reference digest";
            case OWNERSHIP_UNAVAILABLE -> "ownership unavailable";
            case AMBIGUOUS_IDENTITY -> "ambiguous archive identity";
            case INVALID_SELECTION -> "invalid archive selection";
            case VERIFICATION_FAILED -> "verification could not complete";
        });
        result.expectedSizeBytes().ifPresent(size -> lines.add("Expected bytes: " + size));
        result.actualStreamedSizeBytes().ifPresent(size -> lines.add("Actual streamed bytes: " + size));
        result.expectedSha256().ifPresent(digest -> lines.add("Expected SHA-256: " + digest));
        result.actualSha256().ifPresent(digest -> lines.add("Actual SHA-256: " + digest));
        result.detail().ifPresent(detail -> lines.add("Detail: " + sanitize(detail)));
        result.storageFailure().ifPresent(kind -> lines.add("Storage failure: " + kind.name()));
        if (result.status() == RemoteBackupVerificationResult.Status.VERIFIED)
            lines.add("Digest verification does not establish ZIP validity or successful restoration");
        return List.copyOf(lines);
    }

    static List<String> download(RemoteBackupDownloadResult result) {
        List<String> lines = new ArrayList<>();
        lines.add("Download: " + switch (result.status()) {
            case DOWNLOADED -> "verified and published locally";
            case INVALID_SELECTION -> "invalid archive selection";
            case ARCHIVE_MISSING -> "archive missing";
            case UNMANAGED_ARCHIVE -> "unmanaged archive; verified downloads require ownership metadata";
            case OWNERSHIP_UNAVAILABLE -> "ownership unavailable";
            case AMBIGUOUS_IDENTITY -> "ambiguous archive ownership";
            case SIZE_MISMATCH -> "recorded size mismatch";
            case DIGEST_MISMATCH -> "SHA-256 mismatch";
            case ZIP_INVALID -> "download matched its digest but failed ZIP validation";
            case DESTINATION_INVALID -> "download destination is unavailable or unsupported";
            case DESTINATION_EXISTS -> "destination already exists; it was not overwritten";
            case TRANSFER_FAILED -> "transfer failed";
            case FINALIZATION_FAILED -> "local publication failed";
        });
        lines.add("Filename: " + sanitize(result.remoteArchive().segments().getLast()));
        result.localArchive().ifPresent(path -> lines.add("Published local archive: " + sanitize(path.toString())));
        result.transferredBytes().ifPresent(bytes -> lines.add("Downloaded bytes: " + bytes));
        result.actualSha256().ifPresent(digest -> lines.add("SHA-256 verified: " + result.expectedSha256().filter(digest::equals).isPresent()));
        if (result.zipValidated()) lines.add("ZIP validation: passed");
        if (result.status() == RemoteBackupDownloadResult.Status.DOWNLOADED)
            lines.add("The archive has not been restored automatically");
        result.remainingTemporaryFile().ifPresent(path -> lines.add("Warning: temporary file remains: " + sanitize(path.toString())));
        result.detail().ifPresent(detail -> lines.add("Detail: " + sanitize(detail)));
        result.storageFailure().ifPresent(kind -> lines.add("Storage failure: " + kind.name()));
        return List.copyOf(lines);
    }

    static String sanitize(String value) { return value.replaceAll("[\\p{Cntrl}]", "?"); }

    private static String consistency(RemoteBackupEntry.Status status) {
        return switch (status) {
            case MANAGED_SIZE_MATCH -> "managed; recorded size matches (not SHA-256 verified)";
            case MANAGED_SIZE_MISMATCH -> "recorded size mismatch";
            case MANAGED_SIZE_UNKNOWN -> "managed; observed size unavailable";
            case UNMANAGED -> "unmanaged";
            case MISSING_ARCHIVE -> "missing archive";
            case AMBIGUOUS_IDENTITY -> "ambiguous ownership";
            case OWNERSHIP_UNKNOWN -> "ownership unknown";
            case ARCHIVE_METADATA_UNAVAILABLE, INAPPROPRIATE_TARGET -> "remote metadata unavailable or inappropriate";
        };
    }
}
