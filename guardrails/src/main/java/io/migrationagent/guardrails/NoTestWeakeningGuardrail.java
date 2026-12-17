package io.migrationagent.guardrails;

import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Rejects a patch that, within a test file, adds {@code @Disabled}/
 * {@code @Ignore}, or leaves the file with fewer assertion calls than it had
 * before, or fewer exact ones ({@code assertEquals} swapped for
 * {@code assertTrue}). These are line counts, not a comparison of what each
 * test demands: changing an expected value from 90 to 95 gets through here.
 * The final check, which re-runs the tests as they were before the agent
 * touched them, is what catches that.
 */
public final class NoTestWeakeningGuardrail implements GuardrailRule {

    private static final Pattern TEST_ROOT = Pattern.compile("src/test/(java|kotlin)/");
    private static final Pattern DISABLING_ANNOTATION = Pattern.compile("@(\\w+\\.)*(Disabled|Ignore)\\b");
    private static final Pattern ASSERTION_CALL = Pattern.compile("\\b(assert\\w*|verify|fail)\\s*\\(");

    private static final Pattern EXACT_ASSERTION = Pattern.compile(
            "\\b(assert(Equals|ArrayEquals|IterableEquals|LinesMatch|Same|Throws|ThrowsExactly)"
                    + "|isEqualTo|isSameAs|isEqualByComparingTo|hasSize|contains(Exactly|Only)\\w*"
                    + "|isExactlyInstanceOf|isInstanceOf|verify)\\s*\\(");

    @Override
    public String name() {
        return "NO_TEST_WEAKENING";
    }

    @Override
    public GuardrailVerdict check(String unifiedDiff, Path repoRoot) {
        for (UnifiedDiff.FileDiff file : UnifiedDiff.parse(unifiedDiff)) {
            boolean touchesTestRoot = TEST_ROOT.matcher(file.oldPath()).find()
                    || (file.newPath() != null && TEST_ROOT.matcher(file.newPath()).find());
            if (!touchesTestRoot || file.isFullFileDeletion()) {
                continue;
            }

            for (String addedLine : file.addedLines()) {
                if (DISABLING_ANNOTATION.matcher(addedLine).find()) {
                    return GuardrailVerdict.rejected(name(),
                            "adds @Disabled/@Ignore in test file " + file.oldPath());
                }
            }

            int removedAssertions = countMatches(file.removedLines(), ASSERTION_CALL);
            int addedAssertions = countMatches(file.addedLines(), ASSERTION_CALL);
            if (removedAssertions > addedAssertions) {
                return GuardrailVerdict.rejected(name(),
                        "reduces assertion count in " + file.oldPath()
                                + " (removed " + removedAssertions + ", added " + addedAssertions + ")");
            }

            int removedExact = countMatches(file.removedLines(), EXACT_ASSERTION);
            int addedExact = countMatches(file.addedLines(), EXACT_ASSERTION);
            if (removedExact > addedExact) {
                return GuardrailVerdict.rejected(name(),
                        "swaps an exact assertion for a looser one in " + file.oldPath());
            }
        }
        return GuardrailVerdict.ok();
    }

    private int countMatches(List<String> lines, Pattern pattern) {
        int count = 0;
        for (String line : lines) {
            if (pattern.matcher(line).find()) {
                count++;
            }
        }
        return count;
    }
}
