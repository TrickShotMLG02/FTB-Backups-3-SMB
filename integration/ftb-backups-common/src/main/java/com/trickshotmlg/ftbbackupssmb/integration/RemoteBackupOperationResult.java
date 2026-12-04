package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.storage.StorageException;

import java.util.Objects;
import java.util.Optional;

/** Immutable operation outcome that preserves a domain result if later Storage cleanup fails. */
public record RemoteBackupOperationResult<T>(Outcome outcome, Optional<T> value,
                                             Optional<Failure> failure, Optional<Failure> closeFailure) {
    public RemoteBackupOperationResult {
        Objects.requireNonNull(outcome);
        value = Objects.requireNonNull(value);
        failure = Objects.requireNonNull(failure);
        closeFailure = Objects.requireNonNull(closeFailure);
        if (outcome == Outcome.SUCCESS && (value.isEmpty() || failure.isPresent() || closeFailure.isPresent()))
            throw new IllegalArgumentException("Successful operation must have a value and no failures");
        if (outcome == Outcome.DOMAIN_UNSUCCESSFUL && (value.isEmpty() || failure.isPresent() || closeFailure.isPresent()))
            throw new IllegalArgumentException("Domain failure must preserve its result value");
        if (outcome == Outcome.RESOURCE_CLEANUP_FAILED && (value.isEmpty() || closeFailure.isEmpty()))
            throw new IllegalArgumentException("Cleanup failure must preserve its completed domain result");
        if (outcome == Outcome.EXECUTION_FAILED && failure.isEmpty())
            throw new IllegalArgumentException("Execution failure must include a failure description");
    }

    public enum Outcome { SUCCESS, DOMAIN_UNSUCCESSFUL, EXECUTION_FAILED, RESOURCE_CLEANUP_FAILED }

    public enum FailureKind {
        INVALID_CONFIGURATION, MISSING_CREDENTIALS, AUTHENTICATION_FAILED,
        STORAGE_CREATION_FAILED, STORAGE_OPERATION_FAILED, INVALID_SELECTION,
        ARCHIVE_NOT_FOUND, UNEXPECTED, STORAGE_CLOSE_FAILED
    }

    /** Safe diagnostic information; exception messages and credentials are deliberately not retained. */
    public record Failure(FailureKind kind, String message, Optional<StorageException.Kind> storageKind) {
        public Failure {
            Objects.requireNonNull(kind);
            Objects.requireNonNull(message);
            storageKind = Objects.requireNonNull(storageKind);
        }
    }
}
