package io.migrationagent.cli;

import io.migrationagent.agent.AgentLoop;
import io.migrationagent.agent.ReferenceTests;
import io.migrationagent.buildparse.BuildResult;
import io.migrationagent.guardrails.PostSuccessVerifier;
import io.migrationagent.rewrite.SpringBootVersionDetector;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The one definition of "this migration worked", shared by {@code migrate},
 * {@code serve} and {@code evaluate}.
 */
final class MigrationVerifier {

    @FunctionalInterface
    interface Rebuild {
        BuildResult run() throws IOException;
    }

    /**
     * @param resolved         the migration worked, and nothing below contradicts it
     * @param build            the build the verdict rests on: the one with the original tests put
     *                         back, if the agent had changed any
     * @param violations       why a passing build still isn't trusted; empty if it never passed
     * @param editedTestFiles  test files the agent changed
     */
    record Verdict(boolean resolved, BuildResult build, List<String> violations, List<String> editedTestFiles) {
    }

    private MigrationVerifier() {
    }

    static Verdict verify(
            BuildResult baseline, BuildResult finalBuild, ReferenceTests originalTests, Path workspace, Rebuild rebuild)
            throws IOException {
        List<String> edited = originalTests.changedIn(workspace);
        if (!AgentLoop.isResolved(finalBuild)) {
            return new Verdict(false, finalBuild, List.of(), edited);
        }

        List<String> violations = new ArrayList<>(new PostSuccessVerifier().verify(baseline, finalBuild).violations());
        if (!new SpringBootVersionDetector().isBoot3OrHigher(Files.readString(workspace.resolve("pom.xml")))) {
            violations.add("pom.xml does not declare a Spring Boot 3 parent");
        }
        if (!violations.isEmpty() || edited.isEmpty()) {
            return new Verdict(violations.isEmpty(), finalBuild, violations, edited);
        }

        System.out.println("The agent changed " + edited.size() + " test file(s). Re-running the original tests...");
        ReferenceTests agentTests = ReferenceTests.capture(workspace);
        originalTests.restoreInto(workspace);
        BuildResult withOriginalTests = rebuild.run();
        if (AgentLoop.isResolved(withOriginalTests)
                && new PostSuccessVerifier().verify(baseline, withOriginalTests).passed()) {
            return new Verdict(true, withOriginalTests, List.of(), edited);
        }

        agentTests.restoreInto(workspace); // leave the agent's version in place for a person to review
        return new Verdict(false, finalBuild, List.of(
                "passes only with the agent's changes to the tests, so a person must review them: "
                        + String.join(", ", edited)), edited);
    }
}
