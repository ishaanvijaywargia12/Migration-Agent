package io.migrationagent.cli;

import io.migrationagent.llm.Redactor;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Runs submitted migrations strictly one at a time, with a small bounded
 * queue. One worker on purpose: every sandboxed build container is capped
 * at 4GB/2 CPUs, so two concurrent migrations on one modest instance would
 * just thrash, and a long queue would let one caller burn the whole
 * free-tier LLM budget. A full queue rejects rather than blocks.
 *
 * <p>Job state is in memory only — a restart forgets job metadata, though
 * every run's reports and traces remain on disk under the runs directory.
 */
final class MigrationJobs {

    enum Status { QUEUED, RUNNING, COMPLETED, FAILED }

    /** {@code resolved} is null until the job completes. */
    record Job(
            String id, String repoUrl, String commit, Status status,
            Instant submittedAt, Instant startedAt, Instant finishedAt,
            Boolean resolved, Path runDir, String error) {
    }

    record Result(boolean resolved, Path runDir) {
    }

    @FunctionalInterface
    interface Runner {
        Result run(String jobId, String repoUrl, String commit) throws Exception;
    }

    static final class QueueFullException extends Exception {
        QueueFullException() {
            super("Job queue is full — try again later");
        }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor worker;
    private final Runner runner;

    MigrationJobs(int maxQueued, Runner runner) {
        this.runner = runner;
        this.worker = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(maxQueued),
                task -> {
                    Thread thread = new Thread(task, "migration-worker");
                    thread.setDaemon(true);
                    return thread;
                });
    }

    Job submit(String repoUrl, String commit) throws QueueFullException {
        String id = newJobId();
        Job queued = new Job(id, repoUrl, commit, Status.QUEUED, Instant.now(), null, null, null, null, null);
        jobs.put(id, queued);
        try {
            worker.execute(() -> execute(id));
        } catch (RejectedExecutionException full) {
            jobs.remove(id);
            throw new QueueFullException();
        }
        return queued;
    }

    Optional<Job> get(String id) {
        return Optional.ofNullable(jobs.get(id));
    }

    void shutdownNow() {
        worker.shutdownNow();
    }

    private void execute(String id) {
        Job queued = jobs.get(id);
        Job running = new Job(id, queued.repoUrl(), queued.commit(), Status.RUNNING,
                queued.submittedAt(), Instant.now(), null, null, null, null);
        jobs.put(id, running);
        System.out.println("[job " + id + "] started " + queued.repoUrl() + " @ " + queued.commit());
        try {
            Result result = runner.run(id, queued.repoUrl(), queued.commit());
            jobs.put(id, new Job(id, running.repoUrl(), running.commit(), Status.COMPLETED,
                    running.submittedAt(), running.startedAt(), Instant.now(),
                    result.resolved(), result.runDir(), null));
            System.out.println("[job " + id + "] completed, resolved=" + result.resolved());
        } catch (Exception failure) {
            // Redacted defensively: an upstream provider error message is the one
            // place a key-shaped string could plausibly end up in an exception.
            String message = Redactor.redact(String.valueOf(failure.getMessage()));
            jobs.put(id, new Job(id, running.repoUrl(), running.commit(), Status.FAILED,
                    running.submittedAt(), running.startedAt(), Instant.now(),
                    null, null, failure.getClass().getSimpleName() + ": " + message));
            System.out.println("[job " + id + "] failed: " + failure.getClass().getSimpleName() + ": " + message);
        }
    }

    private static String newJobId() {
        byte[] bytes = new byte[8];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
