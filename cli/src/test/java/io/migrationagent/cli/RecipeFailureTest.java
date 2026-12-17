package io.migrationagent.cli;

import io.migrationagent.sandbox.SandboxResult;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class RecipeFailureTest {

    private static String describe(int exitCode, String output) {
        return RecipeFailure.describe(new SandboxResult(exitCode, output, Duration.ZERO));
    }

    @Test
    void namesTheCause() {
        assertThat(describe(1, "[INFO] BUILD FAILURE\n[ERROR] \n[ERROR] Failed to download gradle.zip\n[ERROR] Re-run Maven"))
                .endsWith("Failed to download gradle.zip");
        assertThat(describe(137, "[INFO] Running recipe(s)...\nKilled")).contains("out of memory");
        assertThat(describe(SandboxResult.TIMED_OUT, "[ERROR] late")).endsWith("it timed out");
        assertThat(describe(1, "")).endsWith("exited with code 1");
    }
}
