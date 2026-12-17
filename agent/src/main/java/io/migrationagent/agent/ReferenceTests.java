package io.migrationagent.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Every file under {@code src/test}, held in memory as it was at one moment.
 *
 * <p>Captured after the OpenRewrite recipe and before the agent starts, this is
 * the project's own test suite with only deterministic changes in it. Putting it
 * back once the agent says it's done answers the question that counting tests or
 * reading diffs can't: do the original tests pass, whatever the agent did to them?
 *
 * <p>Only the standard {@code src/test} layout is covered. A build pointed at
 * another test folder is refused by the {@code NO_TEST_CONFIG_CHANGE} guardrail.
 */
public final class ReferenceTests {

    private final Map<String, byte[]> files;

    private ReferenceTests(Map<String, byte[]> files) {
        this.files = files;
    }

    /** The tests exactly as they are now. */
    public static ReferenceTests capture(Path repoRoot) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        for (Path file : testFiles(repoRoot)) {
            files.put(repoRoot.relativize(file).toString(), Files.readAllBytes(file));
        }
        return new ReferenceTests(files);
    }

    /** The tests as they are now, plus the same package renames the loop's triage step would make. */
    public static ReferenceTests captureBeforeAgent(Path repoRoot) throws IOException {
        ReferenceTests tests = capture(repoRoot);
        JavaxJakartaAutoFixer fixer = new JavaxJakartaAutoFixer();
        tests.files.replaceAll((path, content) -> path.endsWith(".java") ? fixer.fix(content) : content);
        return tests;
    }

    /** Test files added, removed or edited since the capture, relative to the repo root. */
    public List<String> changedIn(Path repoRoot) throws IOException {
        // Compared after the package renames, so triage fixing an import isn't counted as an edit.
        Map<String, byte[]> now = captureBeforeAgent(repoRoot).files;
        TreeSet<String> paths = new TreeSet<>(files.keySet());
        paths.addAll(now.keySet());
        return paths.stream().filter(path -> !Arrays.equals(files.get(path), now.get(path))).toList();
    }

    /** Makes the repo's test folders match the capture again, removing anything added since. */
    public void restoreInto(Path repoRoot) throws IOException {
        for (Path file : testFiles(repoRoot)) {
            if (!files.containsKey(repoRoot.relativize(file).toString())) {
                Files.delete(file);
            }
        }
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            Path file = repoRoot.resolve(entry.getKey());
            Files.createDirectories(file.getParent());
            Files.write(file, entry.getValue());
        }
    }

    private static List<Path> testFiles(Path repoRoot) throws IOException {
        Path testFolder = Path.of("src", "test");
        try (Stream<Path> walk = Files.walk(repoRoot)) {
            return walk.filter(Files::isRegularFile).filter(file -> {
                Path relative = repoRoot.relativize(file);
                for (int i = 0; i + 2 < relative.getNameCount(); i++) {
                    String name = relative.getName(i).toString();
                    if (name.equals("target") || name.equals(".git")) {
                        return false;
                    }
                    if (relative.subpath(i, i + 2).equals(testFolder)) {
                        return true;
                    }
                }
                return false;
            }).toList();
        }
    }
}
