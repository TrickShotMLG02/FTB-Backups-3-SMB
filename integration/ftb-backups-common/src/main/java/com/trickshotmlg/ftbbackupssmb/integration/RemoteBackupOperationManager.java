package com.trickshotmlg.ftbbackupssmb.integration;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One-server-lifecycle asynchronous facade for {@link RemoteBackupAdministration}. It uses one lazily created
 * dedicated worker and a one-entry bounded queue, with admission limited to one unfinished operation. A new request
 * may occupy that queue only while the prior operation has finished and its completion observers are returning;
 * additional submissions are explicitly rejected. Results complete on the worker thread (or on the attaching thread if already complete);
 * adapters must schedule Minecraft feedback on their own server thread.
 *
 * <p>Shutdown stops admission, interrupts the worker as a cancellation request, and waits only for the supplied
 * bounded duration. SMB I/O or namespace-monitor acquisition may not stop immediately; a false termination result
 * means the worker is still unwinding and its own execution path retains responsibility for closing Storage. No
 * cross-process locking is provided.
 */
public final class RemoteBackupOperationManager implements AutoCloseable {
    private static final Duration DEFAULT_SHUTDOWN_WAIT = Duration.ofSeconds(2);
    private final Object gate = new Object();
    private final RemoteBackupAdministration administration;
    private final ThreadPoolExecutor executor;
    private Active<?> active;
    private boolean shuttingDown;

    public RemoteBackupOperationManager(RemoteBackupAdministration administration) {
        this.administration = Objects.requireNonNull(administration);
        ThreadFactory threads = task -> {
            Thread worker = new Thread(task, "ftbbackupssmb-admin-operation");
            worker.setDaemon(true);
            return worker;
        };
        this.executor = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(1), threads, new ThreadPoolExecutor.AbortPolicy());
    }

    /** Captures the operation's immutable SMB settings before acceptance; Storage is still opened by the worker. */
    public <T> Submission<T> submit(RemoteBackupAdministration.Request<T> request) {
        Objects.requireNonNull(request);
        RemoteBackupAdministration.Prepared<T> prepared = administration.prepare(request);
        Active<T> run = new Active<>(prepared);
        run.cancellationRequester = () -> requestCancellation(run);
        synchronized (gate) {
            if (shuttingDown) return Submission.rejected(SubmissionStatus.REJECTED_SHUTDOWN);
            if (active != null) return Submission.rejected(SubmissionStatus.REJECTED_BUSY);
            active = run;
            try {
                executor.execute(() -> execute(run));
            } catch (RuntimeException rejected) {
                active = null;
                return Submission.rejected(shuttingDown ? SubmissionStatus.REJECTED_SHUTDOWN : SubmissionStatus.REJECTED_BUSY);
            }
        }
        return Submission.accepted(run);
    }

    private <T> void execute(Active<T> run) {
        run.worker.set(Thread.currentThread());
        OperationCompletion<T> completion;
        if (run.cancellationRequested.get()) {
            completion = new OperationCompletion<>(run.id, CompletionStatus.CANCELLED, Optional.empty(), true, Instant.now());
        } else {
            try {
                RemoteBackupOperationResult<T> result = administration.execute(run.prepared);
                CompletionStatus status = switch (result.outcome()) {
                    case SUCCESS -> CompletionStatus.COMPLETED;
                    case DOMAIN_UNSUCCESSFUL -> CompletionStatus.DOMAIN_UNSUCCESSFUL;
                    case EXECUTION_FAILED, RESOURCE_CLEANUP_FAILED -> CompletionStatus.FAILED;
                };
                if (run.cancellationRequested.get() && Thread.currentThread().isInterrupted()
                        && result.outcome() == RemoteBackupOperationResult.Outcome.EXECUTION_FAILED)
                    status = CompletionStatus.CANCELLED;
                completion = new OperationCompletion<>(run.id, status, Optional.of(result),
                        run.cancellationRequested.get(), Instant.now());
            } catch (Error fatal) {
                release(run);
                run.completion.completeExceptionally(fatal);
                throw fatal;
            }
        }
        release(run);
        // Completing outside the gate prevents inline completion observers from running under an internal lock.
        run.completion.complete(completion);
    }

    private void release(Active<?> run) {
        synchronized (gate) {
            run.finished = true;
            run.worker.set(null);
            if (active == run) active = null;
        }
    }

    /** Returns an immutable status view without contacting storage or retaining completed operation history. */
    public StatusSnapshot status() {
        synchronized (gate) {
            Active<?> current = active;
            return current == null
                    ? new StatusSnapshot(shuttingDown, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), false)
                    : new StatusSnapshot(shuttingDown, Optional.of(current.id), Optional.of(current.prepared.kind()),
                    current.prepared.archiveFilename(), Optional.of(current.startedAt), current.cancellationRequested.get());
        }
    }

    /** Requests interruption and waits at most {@code timeout}; interruption does not prove a blocked SMB call stopped. */
    public ShutdownResult shutdown(Duration timeout) {
        Objects.requireNonNull(timeout);
        if (timeout.isNegative()) throw new IllegalArgumentException("Shutdown timeout cannot be negative");
        Active<?> running;
        synchronized (gate) {
            shuttingDown = true;
            running = active;
            if (running != null) requestCancellationLocked(running);
            executor.shutdown();
        }
        boolean terminated = false;
        boolean interrupted = false;
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            terminated = executor.awaitTermination(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException failure) {
            interrupted = true;
        }
        if (!terminated) {
            long remaining = Math.max(0, deadline - System.nanoTime());
            if (!interrupted && remaining > 0) {
                try { terminated = executor.awaitTermination(remaining, TimeUnit.NANOSECONDS); }
                catch (InterruptedException failure) { interrupted = true; }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        return new ShutdownResult(terminated, running != null, interrupted);
    }

    /** Idempotent bounded shutdown. Call {@link #shutdown(Duration)} when the caller must inspect termination status. */
    @Override public void close() { shutdown(DEFAULT_SHUTDOWN_WAIT); }

    private CancellationRequest requestCancellation(Active<?> run) {
        synchronized (gate) { return requestCancellationLocked(run); }
    }

    private CancellationRequest requestCancellationLocked(Active<?> run) {
        if (run.finished || active != run) return CancellationRequest.ALREADY_FINISHED;
        boolean first = run.cancellationRequested.compareAndSet(false, true);
        Thread worker = run.worker.get();
        if (worker != null) worker.interrupt();
        return first ? CancellationRequest.REQUESTED : CancellationRequest.ALREADY_REQUESTED;
    }

    public enum SubmissionStatus { ACCEPTED, REJECTED_BUSY, REJECTED_SHUTDOWN }
    public enum CancellationRequest { REQUESTED, ALREADY_REQUESTED, ALREADY_FINISHED, NOT_ACCEPTED }
    public enum CompletionStatus { COMPLETED, DOMAIN_UNSUCCESSFUL, FAILED, CANCELLED }

    public record ShutdownResult(boolean terminated, boolean cancellationRequested, boolean callerInterrupted) { }

    public record StatusSnapshot(boolean shuttingDown, Optional<UUID> operationId,
                                 Optional<RemoteBackupAdministration.Kind> operation,
                                 Optional<String> archiveFilename, Optional<Instant> startedAt,
                                 boolean cancellationRequested) {
        public StatusSnapshot {
            Objects.requireNonNull(operationId); Objects.requireNonNull(operation);
            Objects.requireNonNull(archiveFilename); Objects.requireNonNull(startedAt);
        }
        public boolean active() { return operationId.isPresent(); }
    }

    /** Operation completion is immutable; its domain result remains available after resource-close failures. */
    public record OperationCompletion<T>(UUID operationId, CompletionStatus status,
                                         Optional<RemoteBackupOperationResult<T>> result,
                                         boolean cancellationRequested, Instant completedAt) {
        public OperationCompletion {
            Objects.requireNonNull(operationId); Objects.requireNonNull(status);
            result = Objects.requireNonNull(result); Objects.requireNonNull(completedAt);
        }
    }

    /** Accepted submissions expose a read-only completion stage and cancellation request, not the mutable future. */
    public static final class Submission<T> {
        private final UUID operationId;
        private final SubmissionStatus status;
        private final CompletionStage<OperationCompletion<T>> completion;
        private final java.util.function.Supplier<CancellationRequest> cancellation;

        private Submission(UUID operationId, SubmissionStatus status, CompletionStage<OperationCompletion<T>> completion,
                           java.util.function.Supplier<CancellationRequest> cancellation) {
            this.operationId = operationId; this.status = status; this.completion = completion; this.cancellation = cancellation;
        }
        private static <T> Submission<T> accepted(Active<T> run) {
            return new Submission<>(run.id, SubmissionStatus.ACCEPTED, run.completion.minimalCompletionStage(),
                    run.cancellationRequester);
        }
        private static <T> Submission<T> rejected(SubmissionStatus status) {
            return new Submission<>(null, status, null, null);
        }
        public Optional<UUID> operationId() { return Optional.ofNullable(operationId); }
        public SubmissionStatus status() { return status; }
        public Optional<CompletionStage<OperationCompletion<T>>> completion() { return Optional.ofNullable(completion); }
        public CancellationRequest requestCancellation() {
            if (status != SubmissionStatus.ACCEPTED) return CancellationRequest.NOT_ACCEPTED;
            return cancellation.get();
        }
    }

    private static final class Active<T> {
        final UUID id = UUID.randomUUID();
        final RemoteBackupAdministration.Prepared<T> prepared;
        final CompletableFuture<OperationCompletion<T>> completion = new CompletableFuture<>();
        final AtomicBoolean cancellationRequested = new AtomicBoolean();
        final AtomicReference<Thread> worker = new AtomicReference<>();
        final Instant startedAt = Instant.now();
        java.util.function.Supplier<CancellationRequest> cancellationRequester;
        volatile boolean finished;
        Active(RemoteBackupAdministration.Prepared<T> prepared) { this.prepared = prepared; }
    }
}
