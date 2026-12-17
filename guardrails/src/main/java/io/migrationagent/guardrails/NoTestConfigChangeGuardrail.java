package io.migrationagent.guardrails;

import java.nio.file.Path;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Rejects a patch that changes which tests Maven runs, or whether their
 * failures count: pointing the build at another test folder, skipping tests,
 * ignoring failures, or reconfiguring the test plugins.
 */
public final class NoTestConfigChangeGuardrail implements GuardrailRule {

    private static final Pattern BUILD_CONFIG = Pattern.compile("(^|/)(pom\\.xml|\\.mvn/.*)$");
    private static final Pattern TEST_SETTING = Pattern.compile(
            "testSourceDirectory|skipTests|skipITs|maven\\.test\\.skip|testFailureIgnore|test\\.failure\\.ignore"
                    + "|maven-surefire-plugin|maven-failsafe-plugin|add-test-source|<(excludedG|g)roups>");

    @Override
    public String name() {
        return "NO_TEST_CONFIG_CHANGE";
    }

    @Override
    public GuardrailVerdict check(String unifiedDiff, Path repoRoot) {
        for (UnifiedDiff.FileDiff file : UnifiedDiff.parse(unifiedDiff)) {
            String path = "/dev/null".equals(file.oldPath()) ? file.newPath() : file.oldPath();
            if (path == null || !BUILD_CONFIG.matcher(path).find()) {
                continue;
            }
            boolean touchesTestSetting = Stream.concat(file.addedLines().stream(), file.removedLines().stream())
                    .anyMatch(line -> TEST_SETTING.matcher(line).find());
            if (touchesTestSetting) {
                return GuardrailVerdict.rejected(name(), "changes how tests are run in " + path);
            }
        }
        return GuardrailVerdict.ok();
    }
}
