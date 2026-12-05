package com.trickshotmlg.ftbbackupssmb;

import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupVerificationResult;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupInspection;
import com.trickshotmlg.ftbbackupssmb.storage.FileMetadata;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import org.junit.jupiter.api.Test;

import java.time.Instant;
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
}
