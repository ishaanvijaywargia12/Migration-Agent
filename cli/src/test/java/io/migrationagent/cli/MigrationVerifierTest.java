package io.migrationagent.cli;

import io.migrationagent.agent.ReferenceTests;
import io.migrationagent.buildparse.BuildResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MigrationVerifierTest {

    private static final String STRICT_TEST = "assertEquals(90.0, order.getTotal());";
    private static final String LOOSE_TEST = "assertEquals(95.0, order.getTotal());";
    private static final BuildResult PASSING = build(3, 0, 0);
    private static final BuildResult FAILING = build(3, 1, 1);

    @TempDir
    Path workspace;
    private Path testFile;

    @BeforeEach
    void createProject() throws IOException {
        testFile = workspace.resolve("shop/src/test/java/OrderTest.java");
        Files.createDirectories(testFile.getParent());
        Files.writeString(testFile, STRICT_TEST);
        writePom("3.2.5");
    }

    @Test
    void trustsAPassingBuildWithoutRebuildingWhenTheAgentLeftTheTestsAlone() throws IOException {
        ReferenceTests original = ReferenceTests.captureBeforeAgent(workspace);

        var verdict = MigrationVerifier.verify(PASSING, PASSING, original, workspace, () -> {
            throw new AssertionError("no rebuild needed");
        });

        assertThat(verdict.resolved()).isTrue();
        assertThat(verdict.editedTestFiles()).isEmpty();
    }

    @Test
    void refusesAMigrationThatPassesOnlyBecauseTheAgentChangedATest() throws IOException {
        ReferenceTests original = ReferenceTests.captureBeforeAgent(workspace);
        Files.writeString(testFile, LOOSE_TEST);

        var verdict = MigrationVerifier.verify(PASSING, PASSING, original, workspace, () -> {
            assertThat(testFile).hasContent(STRICT_TEST);
            return FAILING;
        });

        assertThat(verdict.resolved()).isFalse();
        assertThat(verdict.violations()).singleElement().asString().contains("OrderTest.java");
        assertThat(testFile).as("the agent's version is kept for review").hasContent(LOOSE_TEST);
    }

    @Test
    void acceptsAnEditedTestWhenTheOriginalPassesToo() throws IOException {
        ReferenceTests original = ReferenceTests.captureBeforeAgent(workspace);
        Files.writeString(testFile, LOOSE_TEST);
        Path addedByAgent = testFile.resolveSibling("ExtraTest.java");
        Files.writeString(addedByAgent, "class ExtraTest {}");

        var verdict = MigrationVerifier.verify(PASSING, PASSING, original, workspace, () -> PASSING);

        assertThat(verdict.resolved()).isTrue();
        assertThat(verdict.editedTestFiles()).hasSize(2);
        assertThat(testFile).hasContent(STRICT_TEST);
        assertThat(addedByAgent).doesNotExist();
    }

    @Test
    void aPackageRenameByTriageIsNotAnAgentEdit() throws IOException {
        Files.writeString(testFile, "import javax.persistence.Entity;\nimport javax.transaction.xa.XAException;\n");
        ReferenceTests original = ReferenceTests.captureBeforeAgent(workspace);
        Files.writeString(testFile, "import jakarta.persistence.Entity;\nimport javax.transaction.xa.XAException;\n");

        assertThat(original.changedIn(workspace)).isEmpty();
    }

    @Test
    void refusesFewerTestsThanTheOriginalAndAProjectStillOnBoot2() throws IOException {
        ReferenceTests original = ReferenceTests.captureBeforeAgent(workspace);
        writePom("2.7.18");

        var verdict = MigrationVerifier.verify(PASSING, build(2, 0, 0), original, workspace, () -> PASSING);

        assertThat(verdict.resolved()).isFalse();
        assertThat(verdict.violations()).hasSize(2);
    }

    @Test
    void aFailingBuildIsNeverResolved() throws IOException {
        ReferenceTests original = ReferenceTests.captureBeforeAgent(workspace);

        var verdict = MigrationVerifier.verify(PASSING, FAILING, original, workspace, () -> PASSING);

        assertThat(verdict.resolved()).isFalse();
        assertThat(verdict.violations()).isEmpty();
    }

    private void writePom(String bootVersion) throws IOException {
        Files.writeString(workspace.resolve("pom.xml"), "<project><parent>"
                + "<artifactId>spring-boot-starter-parent</artifactId><version>" + bootVersion + "</version>"
                + "</parent></project>");
    }

    private static BuildResult build(int tests, int failed, int exitCode) {
        return new BuildResult(true, true, tests, failed, 0, 0, List.of(), Duration.ZERO, exitCode);
    }
}
