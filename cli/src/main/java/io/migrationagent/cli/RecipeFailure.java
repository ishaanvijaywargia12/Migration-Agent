package io.migrationagent.cli;

import io.migrationagent.sandbox.SandboxResult;

/**
 * Says why a recipe run failed. A stalled download or a container out of
 * memory has nothing to do with the repo being migrated, and the user can
 * only tell if the message does.
 */
final class RecipeFailure {

    private static final int SIGKILL_EXIT_CODE = 137;

    private RecipeFailure() {
    }

    static String describe(SandboxResult result) {
        String reason;
        if (result.timedOut()) {
            reason = "it timed out";
        } else if (result.exitCode() == SIGKILL_EXIT_CODE) {
            reason = "it was killed, most likely because Docker ran out of memory";
        } else {
            reason = result.output().lines()
                    .filter(line -> line.startsWith("[ERROR] "))
                    .map(line -> line.substring("[ERROR] ".length()).strip())
                    .filter(line -> !line.isEmpty())
                    .findFirst()
                    .orElse("Maven exited with code " + result.exitCode());
        }
        return "Recipe did not complete: " + reason;
    }
}
