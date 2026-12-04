package com.trickshotmlg.ftbbackupssmb.backup;

import java.io.IOException;

/** A retention pass stopped after an error; result contains only confirmed completed actions. */
public final class RetentionExecutionException extends IOException {
    private final RetentionResult partialResult;
    public RetentionExecutionException(String message, IOException cause, RetentionResult partialResult) {
        super(message, cause); this.partialResult = partialResult;
    }
    public RetentionResult partialResult() { return partialResult; }
}
