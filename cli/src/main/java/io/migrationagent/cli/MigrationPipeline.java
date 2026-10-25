package io.migrationagent.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.migrationagent.agent.AgentLoop;
import io.migrationagent.agent.AgentTool;
import io.migrationagent.agent.GetDependencyTreeTool;
import io.migrationagent.agent.LookupMigrationNoteTool;
import io.migrationagent.agent.ModelCascade;
import io.migrationagent.agent.ProposePatchTool;
import io.migrationagent.agent.ReadFileTool;
import io.migrationagent.agent.RunBuildTool;
import io.migrationagent.agent.RunTestsTool;
import io.migrationagent.agent.SearchCodeTool;
import io.migrationagent.agent.TraceWriter;
import io.migrationagent.buildparse.BuildResult;
import io.migrationagent.guardrails.PostSuccessVerifier;
import io.migrationagent.rewrite.GitDiffSummarizer;
import io.migrationagent.rewrite.RepoDiff;
import io.migrationagent.rewrite.SpringBootMigrationRecipe;
import io.migrationagent.sandbox.RepoCheckout;
import io.migrationagent.sandbox.SandboxResult;
import io.migrationagent.sandbox.SandboxRunner;
import io.migrationagent.sandbox.TestcontainersSandboxRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The full migrate flow — baseline, OpenRewrite recipe, agent loop on
 * whatever still fails, then {@link PostSuccessVerifier} against the
 * original baseline. Shared by {@link MigrateCommand} (CLI) and
 * {@link ServeCommand} (HTTP job API) so both run the exact same verified
 * code path rather than two copies that can drift.
 */
final class MigrationPipeline {

    record Request(
            String repoUrl, String commit, String runId, Integer jdkOverride,
            Duration buildTimeout, Duration rewriteTimeout, String provider,
            int budgetSteps, Path envFile, Path providersConfig) {
    }

    record Outcome(Path runDir, MigrateReport report) {
    }

    private final Path runsRoot;

    MigrationPipeline(Path runsRoot) {
        this.runsRoot = runsRoot;
    }

    Outcome run(Request request) throws Exception {
        String resolvedRunId = request.runId() != null
                ? request.runId() : RunIds.defaultRunId(request.repoUrl(), request.commit());
        Path runDir = runsRoot.resolve(resolvedRunId);
        Path workspace = runDir.resolve("workspace");
        Files.createDirectories(runDir);
        Instant startedAt = Instant.now();

        System.out.println("Cloning " + request.repoUrl() + " @ " + request.commit() + " ...");
        new RepoCheckout().checkout(request.repoUrl(), request.commit(), workspace);

        int beforeJdk = request.jdkOverride() != null
                ? request.jdkOverride() : JdkDetection.detectOrDefault(workspace);
        SandboxRunner runner = new TestcontainersSandboxRunner();

        System.out.println("Running baseline build on JDK " + beforeJdk + " (before)...");
        BuildResult beforeBuild = BuildAndTestStep.run(
                runner, workspace, beforeJdk, request.buildTimeout(), runDir.resolve("before-build-output.log"));

        System.out.println("Applying " + SpringBootMigrationRecipe.ACTIVE_RECIPE
                + " (timeout " + request.rewriteTimeout().toSeconds() + "s)...");
        SandboxResult rewriteResult = runner.run(
                workspace,
                SpringBootMigrationRecipe.mavenArgs(),
                SpringBootMigrationRecipe.REQUIRED_JDK_MAJOR_VERSION,
                request.rewriteTimeout());
        Files.writeString(runDir.resolve("rewrite-output.log"), rewriteResult.output());
        System.out.println("Recipe exit code: " + rewriteResult.exitCode());

        RepoDiff diff = new GitDiffSummarizer().diff(workspace);
        int afterJdk = SpringBootMigrationRecipe.REQUIRED_JDK_MAJOR_VERSION;

        if (rewriteResult.exitCode() != 0) {
            System.out.println("Recipe did not complete successfully — stopping before the agent loop.");
            MigrateReport report = writeReport(request, runDir, beforeJdk, beforeBuild, rewriteResult.exitCode(),
                    diff, afterJdk, null, false, List.of(), beforeBuild, List.of(), startedAt);
            return new Outcome(runDir, report);
        }

        System.out.println("Running post-rewrite build on JDK " + afterJdk + " (after)...");
        BuildResult afterRewriteBuild = BuildAndTestStep.run(
                runner, workspace, afterJdk, request.buildTimeout(), runDir.resolve("after-build-output.log"));

        BuildResult finalBuild = afterRewriteBuild;
        boolean agentLoopUsed = false;
        List<String> cascadeProviders = List.of();

        if (AgentLoop.isResolved(afterRewriteBuild)) {
            System.out.println("Recipe alone already resolved everything — no agent loop needed.");
        } else {
            ModelCascade cascade = request.provider() != null
                    ? singleProviderCascade(request)
                    : ProviderBootstrap.loadCascade(request.providersConfig(), request.envFile());
            cascadeProviders = cascade.allProviderNames();
            System.out.println("Starting agent loop (cascade=" + cascadeProviders
                    + ", budget=" + request.budgetSteps() + " steps)...");

            List<AgentTool> tools = List.of(
                    new ReadFileTool(workspace),
                    new SearchCodeTool(workspace),
                    new ProposePatchTool(workspace),
                    new RunBuildTool(runner, workspace, afterJdk, request.buildTimeout()),
                    new RunTestsTool(runner, workspace, afterJdk, request.buildTimeout()),
                    new GetDependencyTreeTool(runner, workspace, afterJdk, request.buildTimeout()),
                    new LookupMigrationNoteTool(Path.of("docs", "migration-notes")));

            try (TraceWriter trace = new TraceWriter(runDir.resolve("trace.jsonl"))) {
                AgentLoop loop = new AgentLoop(
                        cascade, tools, runner, workspace,
                        afterJdk, request.buildTimeout(), trace, runDir.resolve("patches"), request.budgetSteps());
                finalBuild = loop.run(afterRewriteBuild);
            }
            agentLoopUsed = true;
        }

        List<String> postSuccessViolations = List.of();
        if (AgentLoop.isResolved(finalBuild)) {
            PostSuccessVerifier.PostSuccessVerdict verdict = new PostSuccessVerifier().verify(beforeBuild, finalBuild);
            postSuccessViolations = verdict.violations();
            if (!verdict.passed()) {
                System.out.println("WARNING: reported success failed post-success verification: "
                        + postSuccessViolations);
            }
        }

        printSummary(beforeBuild, rewriteResult, diff, afterRewriteBuild, agentLoopUsed, finalBuild, postSuccessViolations);
        MigrateReport report = writeReport(request, runDir, beforeJdk, beforeBuild, rewriteResult.exitCode(), diff,
                afterJdk, afterRewriteBuild, agentLoopUsed, cascadeProviders, finalBuild, postSuccessViolations,
                startedAt);
        return new Outcome(runDir, report);
    }

    private ModelCascade singleProviderCascade(Request request) throws IOException {
        ProviderBootstrap.Bootstrapped bootstrapped =
                ProviderBootstrap.load(request.provider(), request.providersConfig(), request.envFile());
        return ModelCascade.singleTier(bootstrapped.chatClient(), bootstrapped.providerName(), bootstrapped.model());
    }

    private void printSummary(
            BuildResult beforeBuild, SandboxResult rewriteResult, RepoDiff diff,
            BuildResult afterRewriteBuild, boolean agentLoopUsed, BuildResult finalBuild,
            List<String> postSuccessViolations) {
        System.out.println();
        System.out.println("=== Migrate Result ===");
        System.out.println("Before:        compiled=" + beforeBuild.compiled() + " tests=" + beforeBuild.testsTotal());
        System.out.println("Recipe:        exit=" + rewriteResult.exitCode() + " filesChanged=" + diff.fileCount());
        System.out.println("After rewrite: compiled=" + afterRewriteBuild.compiled()
                + " tests=" + afterRewriteBuild.testsTotal()
                + " failed=" + afterRewriteBuild.testsFailed());
        System.out.println("Agent loop used: " + agentLoopUsed);
        System.out.println("Final:         resolved=" + AgentLoop.isResolved(finalBuild)
                + " compiled=" + finalBuild.compiled()
                + " tests=" + finalBuild.testsTotal()
                + " failed=" + finalBuild.testsFailed()
                + " errored=" + finalBuild.testsErrored());
        System.out.println("Post-success verification: "
                + (postSuccessViolations.isEmpty() ? "passed" : "FAILED " + postSuccessViolations));
        System.out.println();
    }

    private MigrateReport writeReport(
            Request request, Path runDir, int beforeJdk, BuildResult beforeBuild, int recipeExitCode, RepoDiff diff,
            int afterJdk, BuildResult afterRewriteBuild, boolean agentLoopUsed,
            List<String> cascadeProviders, BuildResult finalBuild,
            List<String> postSuccessViolations, Instant startedAt) throws IOException {
        MigrateReport report = new MigrateReport(
                request.repoUrl(), request.commit(),
                SpringBootMigrationRecipe.PLUGIN_VERSION,
                SpringBootMigrationRecipe.RECIPE_ARTIFACT_COORDINATES,
                SpringBootMigrationRecipe.ACTIVE_RECIPE,
                beforeJdk, beforeBuild, recipeExitCode, diff,
                afterJdk, afterRewriteBuild, agentLoopUsed, cascadeProviders,
                request.budgetSteps(), finalBuild, postSuccessViolations, startedAt);
        Path reportPath = runDir.resolve("migrate-report.json");
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .enable(SerializationFeature.INDENT_OUTPUT);
        mapper.writeValue(reportPath.toFile(), report);
        System.out.println("Report written to " + reportPath);
        return report;
    }
}
