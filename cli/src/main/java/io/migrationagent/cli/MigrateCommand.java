package io.migrationagent.cli;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Callable;

/**
 * Phase 1 + 2 + 3 + 4 + 5 end to end — see {@link MigrationPipeline} for
 * the actual flow, shared with the {@code serve} HTTP job API.
 */
@Command(name = "migrate", mixinStandardHelpOptions = true,
        description = "Baseline, apply the OpenRewrite recipe, then run the agent loop on whatever still fails.")
final class MigrateCommand implements Callable<Integer> {

    @Option(names = "--repo-url", required = true, description = "Public Git repository URL")
    String repoUrl;

    @Option(names = "--commit", required = true, description = "Commit SHA to check out")
    String commit;

    @Option(names = "--run-id", description = "Defaults to <repo-name>-<short-sha>-<timestamp>")
    String runId;

    @Option(names = "--jdk", description = "Override the *before* JDK major version. Default: detected from pom.xml.")
    Integer jdkOverride;

    @Option(names = "--build-timeout-seconds", defaultValue = "600")
    long buildTimeoutSeconds;

    @Option(names = "--rewrite-timeout-seconds", defaultValue = "1200")
    long rewriteTimeoutSeconds;

    @Option(names = "--provider", description = "Use only this one provider instead of the full cascade in config/providers.yaml.")
    String provider;

    @Option(names = "--budget-steps", defaultValue = "10", description = "Max agent loop iterations.")
    int budgetSteps;

    @Option(names = "--env-file", defaultValue = ".env",
            description = "Path to a .env file with your own provider API keys (bring your own key).")
    String envFile;

    @Option(names = "--providers-config", defaultValue = "config/providers.yaml",
            description = "Path to a providers.yaml config — override to use your own providers/models.")
    String providersConfig;

    /** Distinct from picocli's 1 (crashed) and 2 (bad arguments). */
    static final int UNRESOLVED_EXIT_CODE = 3;

    @Override
    public Integer call() throws Exception {
        MigrationPipeline.Outcome outcome = new MigrationPipeline(Path.of("runs")).run(new MigrationPipeline.Request(
                repoUrl, commit, runId, jdkOverride,
                Duration.ofSeconds(buildTimeoutSeconds), Duration.ofSeconds(rewriteTimeoutSeconds),
                provider, budgetSteps, Path.of(envFile), Path.of(providersConfig)));
        return outcome.report().resolved() ? 0 : UNRESOLVED_EXIT_CODE;
    }
}
