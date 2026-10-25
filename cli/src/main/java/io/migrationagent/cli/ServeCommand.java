package io.migrationagent.cli;

import io.migrationagent.agent.AgentLoop;
import io.migrationagent.rewrite.SpringBootVersionDetector;
import io.migrationagent.sandbox.TestcontainersSandboxRunner;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;

/**
 * Runs the migrate pipeline behind an authenticated, asynchronous HTTP job
 * API — see {@link JobServer}.
 *
 * <p>When this runs in a container that drives the host's Docker daemon
 * through a mounted {@code /var/run/docker.sock} (Docker-outside-of-Docker),
 * the sandbox's bind mounts are resolved by the <i>host</i> daemon, not
 * inside this container. So {@code --runs-dir} and the {@code .m2} cache
 * under {@code user.home} must be mounted at the identical absolute path on
 * both sides, or every sandboxed build silently gets an empty workspace.
 */
@Command(name = "serve", mixinStandardHelpOptions = true,
        description = "Serve the migrate pipeline as an authenticated async HTTP job API.")
final class ServeCommand implements Callable<Integer> {

    static final String TOKEN_ENV = "SPRINGSHIFT_API_TOKEN";
    private static final int MIN_TOKEN_LENGTH = 32;

    @Option(names = "--port", defaultValue = "8080")
    int port;

    @Option(names = "--max-queued", defaultValue = "3", description = "Jobs allowed to wait behind the running one.")
    int maxQueued;

    @Option(names = "--runs-dir", defaultValue = "runs",
            description = "Where run workspaces/reports go. Must be the same absolute path on the Docker host.")
    String runsDir;

    @Option(names = "--build-timeout-seconds", defaultValue = "600")
    long buildTimeoutSeconds;

    @Option(names = "--rewrite-timeout-seconds", defaultValue = "2400",
            description = "Higher than the CLI's default: a fresh server starts with an empty .m2 cache, and the "
                    + "first recipe run spends most of 20 minutes just downloading OpenRewrite.")
    long rewriteTimeoutSeconds;

    @Option(names = "--budget-steps", defaultValue = "10")
    int budgetSteps;

    @Option(names = "--env-file", defaultValue = ".env")
    String envFile;

    @Option(names = "--providers-config", defaultValue = "config/providers.yaml")
    String providersConfig;

    @Override
    public Integer call() throws Exception {
        String token = System.getenv(TOKEN_ENV);
        if (token == null || token.length() < MIN_TOKEN_LENGTH) {
            System.err.println("Refusing to start: " + TOKEN_ENV + " must be set to at least "
                    + MIN_TOKEN_LENGTH + " characters (e.g. `openssl rand -hex 32`).");
            return 2;
        }

        int orphans = TestcontainersSandboxRunner.removeOrphanedSandboxContainers();
        if (orphans > 0) {
            System.out.println("Removed " + orphans + " sandbox container(s) orphaned by a previous run.");
        }

        Path runsRoot = Path.of(runsDir).toAbsolutePath();
        MigrationPipeline pipeline = new MigrationPipeline(runsRoot);
        MigrationJobs jobs = new MigrationJobs(maxQueued, (jobId, repoUrl, commit) -> {
            MigrationPipeline.Outcome outcome = pipeline.run(new MigrationPipeline.Request(
                    repoUrl, commit, jobId, null,
                    Duration.ofSeconds(buildTimeoutSeconds), Duration.ofSeconds(rewriteTimeoutSeconds),
                    null, budgetSteps, Path.of(envFile), Path.of(providersConfig)));
            return new MigrationJobs.Result(isVerifiedMigration(outcome), outcome.runDir());
        });

        JobServer server = new JobServer(port, token, jobs);
        CountDownLatch shutdown = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            jobs.shutdownNow();
            shutdown.countDown();
        }));
        server.start();
        System.out.println("SpringShift job API listening on port " + server.port() + ", runs dir " + runsRoot);
        shutdown.await();
        return 0;
    }

    /**
     * Same bar as the eval harness: a clean build alone isn't proof of a
     * Boot 3 migration, so the final pom must also declare a Boot 3.x parent,
     * and post-success verification against the original baseline must pass.
     */
    private static boolean isVerifiedMigration(MigrationPipeline.Outcome outcome) throws Exception {
        MigrateReport report = outcome.report();
        if (report.recipeExitCode() != 0 || !AgentLoop.isResolved(report.finalBuild())
                || !report.postSuccessViolations().isEmpty()) {
            return false;
        }
        String pom = Files.readString(outcome.runDir().resolve("workspace").resolve("pom.xml"));
        return new SpringBootVersionDetector().isBoot3OrHigher(pom);
    }
}
