package io.migrationagent.cli;

import io.migrationagent.agent.AgentLoop;
import io.migrationagent.agent.ReferenceTests;
import io.migrationagent.buildparse.BuildResult;
import io.migrationagent.sandbox.TestcontainersSandboxRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real Docker, real Maven: breaks the code, then "fixes" it by changing what
 * the test expects, with the same number of tests and assertions. Run with
 * {@code ./mvnw test -Dtest=MigrationVerifierDockerIT -pl cli -am
 * -Dsurefire.failIfNoSpecifiedTests=false}.
 */
class MigrationVerifierDockerIT {

    @Test
    void catchesATestChangedToMatchBrokenCode(@TempDir Path workspace) throws Exception {
        Path source = workspace.resolve("src/main/java/Order.java");
        Path test = workspace.resolve("src/test/java/OrderTest.java");
        write(workspace.resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId>
                    <version>3.2.5</version>
                  </parent>
                  <groupId>com.example</groupId><artifactId>shop</artifactId><version>1</version>
                  <dependencies><dependency>
                    <groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId><scope>test</scope>
                  </dependency></dependencies>
                </project>
                """);
        write(source, orderWithDiscount(10));
        write(test, testExpecting(90));
        BuildResult baseline = build(workspace);
        assertThat(AgentLoop.isResolved(baseline)).isTrue();

        ReferenceTests original = ReferenceTests.captureBeforeAgent(workspace);
        write(source, orderWithDiscount(5));
        write(test, testExpecting(95));
        BuildResult afterAgent = build(workspace);
        assertThat(AgentLoop.isResolved(afterAgent)).as("the build alone is fooled").isTrue();

        var verdict = MigrationVerifier.verify(baseline, afterAgent, original, workspace, () -> build(workspace));

        assertThat(verdict.resolved()).isFalse();
        assertThat(verdict.violations()).singleElement().asString().contains("OrderTest.java");
    }

    private static BuildResult build(Path workspace) throws IOException {
        return BuildAndTestStep.run(new TestcontainersSandboxRunner(), workspace, 17, Duration.ofMinutes(5),
                workspace.resolve("build.log"));
    }

    private static String orderWithDiscount(int percent) {
        return "class Order { int total() { return 100 - " + percent + "; } }";
    }

    private static String testExpecting(int total) {
        return """
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class OrderTest { @Test void discount() { assertEquals(%d, new Order().total()); } }
                """.formatted(total);
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
