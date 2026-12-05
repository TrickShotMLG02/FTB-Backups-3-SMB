package com.trickshotmlg.ftbbackupssmb;

import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupVerificationResult;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupDownloadResult;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupInspection;
import com.trickshotmlg.ftbbackupssmb.storage.FileMetadata;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.*;

class BackupOperationMessagesTest {
    @Test void inspectionDistinguishesUnmanagedMetadataAndSanitizesFilename() {
        RemotePath path = RemotePath.of("manual backup.zip");
        var metadata = new FileMetadata(path, false, 17, Instant.parse("2026-02-01T00:00:00Z"));
        var entry = new RemoteBackupEntry(path, Optional.of(metadata), Optional.empty(),
                RemoteBackupEntry.Status.UNMANAGED, RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED);

        List<String> lines = BackupOperationMessages.inspection(new RemoteBackupInspection(Optional.of(entry), true, List.of()));

        assertTrue(lines.contains("Filename: manual backup.zip"));
        assertTrue(lines.contains("Observed remote size: 17 B"));
        assertTrue(lines.contains("Metadata consistency: unmanaged"));
        assertTrue(lines.contains("Content integrity: not verified"));
        assertFalse(lines.stream().anyMatch(line -> line.contains("SHA-256:")));
    }

    @Test void verificationFormatsMismatchDigestsAndByteCountsWithoutClaimingZipValidity() {
        var result = new RemoteBackupVerificationResult(RemotePath.of("backup.zip"), Optional.of("owner"),
                OptionalLong.of(10), OptionalLong.of(10), Optional.of("a".repeat(64)), Optional.of("b".repeat(64)),
                RemoteBackupVerificationResult.Status.DIGEST_MISMATCH, Instant.EPOCH, Optional.empty(), Optional.empty());

        List<String> lines = BackupOperationMessages.verification(result);

        assertTrue(lines.contains("Verification: SHA-256 mismatch"));
        assertTrue(lines.contains("Expected bytes: 10"));
        assertTrue(lines.contains("Actual streamed bytes: 10"));
        assertTrue(lines.contains("Expected SHA-256: " + "a".repeat(64)));
        assertTrue(lines.contains("Actual SHA-256: " + "b".repeat(64)));
        assertFalse(lines.stream().anyMatch(line -> line.contains("ZIP valid")));
    }

    @Test void verifiedResultStatesOnlyDigestAndByteCountGuarantee() {
        var result = new RemoteBackupVerificationResult(RemotePath.of("backup.zip"), Optional.of("owner"),
                OptionalLong.of(10), OptionalLong.of(10), Optional.of("a".repeat(64)), Optional.of("a".repeat(64)),
                RemoteBackupVerificationResult.Status.VERIFIED, Instant.EPOCH, Optional.empty(), Optional.empty());
        List<String> lines = BackupOperationMessages.verification(result);
        assertTrue(lines.contains("Verification: SHA-256 and byte count verified"));
        assertTrue(lines.stream().anyMatch(line -> line.contains("does not establish ZIP validity")));
    }

    @Test void successfulDownloadFormatsPublicationVerificationAndNoAutomaticRestore() {
        String digest = "c".repeat(64);
        var result = new RemoteBackupDownloadResult(RemotePath.of("backup.zip"), Optional.of("owner"),
                OptionalLong.of(42), OptionalLong.of(42), Optional.of(digest), Optional.of(digest),
                Optional.of(Path.of("server", "ftbbackupssmb", "downloads", "backup.zip")),
                RemoteBackupDownloadResult.Status.DOWNLOADED, true, true, Optional.empty(), Instant.EPOCH,
                Optional.empty(), Optional.empty());

        List<String> lines = BackupOperationMessages.download(result);

        assertTrue(lines.contains("Download: verified and published locally"));
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("Published local archive: ")));
        assertTrue(lines.contains("Downloaded bytes: 42"));
        assertTrue(lines.contains("SHA-256 verified: true"));
        assertTrue(lines.contains("ZIP validation: passed"));
        assertTrue(lines.contains("The archive has not been restored automatically"));
    }

    @Test void downloadFailureAndSuccessfulPublicationCleanupWarningsRemainDistinct() {
        var collision = downloadResult(RemoteBackupDownloadResult.Status.DESTINATION_EXISTS, false, false,
                Optional.empty(), Optional.empty());
        assertTrue(BackupOperationMessages.download(collision).contains(
                "Download: destination already exists; it was not overwritten"));

        var publishedWithTemp = downloadResult(RemoteBackupDownloadResult.Status.DOWNLOADED, true, true,
                Optional.of(Path.of("downloads", ".partial.part")), Optional.empty());
        List<String> lines = BackupOperationMessages.download(publishedWithTemp);
        assertTrue(lines.contains("Download: verified and published locally"));
        assertTrue(lines.stream().anyMatch(line -> line.startsWith("Warning: temporary file remains:")));

        var invalidZip = downloadResult(RemoteBackupDownloadResult.Status.ZIP_INVALID, false, false,
                Optional.empty(), Optional.empty());
        assertTrue(BackupOperationMessages.download(invalidZip).contains(
                "Download: download matched its digest but failed ZIP validation"));

        var transferFailure = downloadResult(RemoteBackupDownloadResult.Status.TRANSFER_FAILED, false, false,
                Optional.empty(), Optional.of("network\nsecret-free diagnostic"));
        List<String> failureLines = BackupOperationMessages.download(transferFailure);
        assertTrue(failureLines.contains("Download: transfer failed"));
        assertTrue(failureLines.stream().anyMatch(line -> line.contains("network?secret-free diagnostic")));
    }

    private static RemoteBackupDownloadResult downloadResult(RemoteBackupDownloadResult.Status status,
            boolean zipValidated, boolean finalized, Optional<Path> remaining, Optional<String> detail) {
        String digest = "d".repeat(64);
        return new RemoteBackupDownloadResult(RemotePath.of("backup.zip"), Optional.of("owner"),
                OptionalLong.of(42), OptionalLong.of(42), Optional.of(digest), Optional.of(digest),
                finalized ? Optional.of(Path.of("downloads", "backup.zip")) : Optional.empty(), status,
                zipValidated, finalized, remaining, Instant.EPOCH, detail, Optional.empty());
    }
}
