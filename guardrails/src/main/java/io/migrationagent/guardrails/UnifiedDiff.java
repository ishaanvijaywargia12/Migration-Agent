package io.migrationagent.guardrails;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal unified-diff parser: just enough structure (per-file path pairs,
 * ordered content lines with their +/-/space prefix) for the guardrail
 * rules to pattern-match against. Not a general-purpose diff/patch library
 * — {@code org.eclipse.jgit.api.ApplyCommand} (used by {@code agent}'s
 * {@code ProposePatchTool}) is what actually applies the patch; this exists
 * purely to let guardrails inspect the diff's *content* before that happens.
 */
final class UnifiedDiff {

    record FileDiff(String oldPath, String newPath, List<String> hunkLines) {

        List<String> addedLines() {
            return hunkLines.stream().filter(l -> l.startsWith("+")).map(l -> l.substring(1)).toList();
        }

        List<String> removedLines() {
            return hunkLines.stream().filter(l -> l.startsWith("-")).map(l -> l.substring(1)).toList();
        }

        boolean isFullFileDeletion() {
            return "/dev/null".equals(newPath);
        }
    }

    private static final Pattern HUNK_HEADER = Pattern.compile("^@@ -\\d+(?:,(\\d+))? \\+\\d+(?:,(\\d+))? @@");

    private UnifiedDiff() {
    }

    static List<FileDiff> parse(String diffText) {
        List<FileDiff> files = new ArrayList<>();
        String[] lines = diffText.split("\n", -1);

        String oldPath = null;
        String newPath = null;
        List<String> hunkLines = null;
        String movedFrom = null;
        int oldLeft = 0;
        int newLeft = 0;

        for (String line : lines) {
            // Inside a hunk, the header's line counts decide what is content. A removed
            // SQL comment prints as "--- ...", which must not pass for a new file header.
            if (hunkLines != null && (oldLeft > 0 || newLeft > 0)) {
                if (line.startsWith("\\")) {
                    continue; // "\ No newline at end of file"
                }
                boolean added = line.startsWith("+");
                boolean removed = line.startsWith("-");
                oldLeft -= added ? 0 : 1;
                newLeft -= removed ? 0 : 1;
                hunkLines.add(added || removed || line.startsWith(" ") ? line : " " + line);
                continue;
            }

            Matcher hunk = HUNK_HEADER.matcher(line);
            if (hunk.find()) {
                oldLeft = hunk.group(1) == null ? 1 : Integer.parseInt(hunk.group(1));
                newLeft = hunk.group(2) == null ? 1 : Integer.parseInt(hunk.group(2));
            } else if (line.startsWith("rename from ") || line.startsWith("copy from ")) {
                movedFrom = line.substring(line.indexOf("from ") + 5).trim();
            } else if (movedFrom != null && (line.startsWith("rename to ") || line.startsWith("copy to "))) {
                // A pure rename has no ---/+++ lines, so it is recorded as its own entry.
                files.add(new FileDiff(movedFrom, line.substring(line.indexOf("to ") + 3).trim(), List.of()));
                movedFrom = null;
            } else if (line.startsWith("--- ")) {
                flush(files, oldPath, newPath, hunkLines);
                oldPath = stripPrefix(line.substring(4).trim());
                newPath = null;
                hunkLines = new ArrayList<>();
            } else if (line.startsWith("+++ ") && hunkLines != null) {
                newPath = stripPrefix(line.substring(4).trim());
            } else if (hunkLines != null && (line.startsWith("+") || line.startsWith("-") || line.startsWith(" "))) {
                hunkLines.add(line);
            }
            // Anything else is ignored: the rules only care about content lines.
        }
        flush(files, oldPath, newPath, hunkLines);
        return files;
    }

    private static void flush(List<FileDiff> files, String oldPath, String newPath, List<String> hunkLines) {
        if (oldPath != null && hunkLines != null) {
            files.add(new FileDiff(oldPath, newPath, hunkLines));
        }
    }

    private static String stripPrefix(String path) {
        if (path.equals("/dev/null")) {
            return path;
        }
        if (path.startsWith("a/") || path.startsWith("b/")) {
            return path.substring(2);
        }
        return path;
    }
}
