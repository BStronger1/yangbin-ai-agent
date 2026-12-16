package com.yangbin.yangbinaiagent.coding;

import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Candidate-only review. No host path, shell command or write authority in the request. */
@Service
public class HunkDiffService {
    public record Input(String diffText, String sessionId, String turnId, List<String> acceptedHunkIds,
                        Map<String,String> beforeContents, Map<String,String> expectedBeforeHashes) {}
    public record Hunk(String hunkId, String filePath, String kind, int oldStart, int oldCount, int newStart,
                       int newCount, String header, List<String> lines, int addedCount, int removedCount,
                       List<String> riskFlags) {}
    public record Parsed(List<Hunk> hunks) {}
    public record Preview(String patch, String sha256, int selectedCount, int skippedCount,
                          boolean conflict, List<String> conflictHunkIds, String effect) {}
    private record Source(String diff, Map<String,String> before) {}
    private static final String MARKER = "\\ No newline at end of file";
    private static final Pattern RANGE = Pattern.compile("@@ -(\\d{1,8})(?:,(\\d{1,8}))? \\+(\\d{1,8})(?:,(\\d{1,8}))? @@( .*)?");
    private static final Pattern META = Pattern.compile("index [a-f\\d]+\\.\\.[a-f\\d]+(?: 100[67]\\d\\d)?|(?:new|deleted) file mode 100[67]\\d\\d");
    private static final Pattern PROTECTED = Pattern.compile("(?i)\\.coding-write-.*|\\.git|\\.ssh|\\.aws|\\.codex|\\.pi|node_modules|\\.yangbin-policy\\.json|\\.?git~\\d+|\\.gitmodules|\\.gitattributes|"
            + "(?:\\.env|credentials|auth|secrets|con|prn|aux|nul|com[0-9]|lpt[0-9])(?:\\..*)?|.*\\.(?:pem|key|p12|pfx)");
    private final CodingService coding;
    private final AgentEventBus events;

    public HunkDiffService(CodingService coding, AgentEventBus events) {
        this.coding = coding;
        this.events = events;
    }
    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid or unsupported unified diff");
    }
    private static String sha(String text) {
        if (text == null) return null;
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static String name(String line, String prefix, String side) {
        check(line.startsWith(prefix));
        String file = line.substring(4).split("\t", 2)[0];
        if (file.equals("/dev/null")) return null;
        if (file.startsWith(side)) file = file.substring(2);
        check(file.length() <= 1024 && !file.contains("..") && !file.matches("(?s).*[\\x00-\\x1f\\x7f\\\\:\"<>|?*].*"));
        for (String p : file.split("/", -1)) {
            check(!p.isEmpty() && !p.startsWith("-") && !p.endsWith(".") && !p.endsWith(" ") && !PROTECTED.matcher(p).matches());
        }
        return file;
    }
    private static int offset(int start, int count) { return count == 0 ? start : start - 1; }
    public static List<Hunk> parseUnifiedDiffHunks(String diff) {
        check(diff != null && diff.getBytes(UTF_8).length <= 2_000_000 && !diff.contains("\0") && UTF_8.newEncoder().canEncode(diff));
        String[] rows = diff.replace("\r\n", "\n").split("\n", -1);
        int n = rows.length, i = 0;
        if (rows[n-1].isEmpty()) n--;
        var hunks = new ArrayList<Hunk>();
        var seen = new HashSet<String>();
        while (i < n) {
            String git = rows[i].startsWith("diff --git ") ? rows[i++] : null;
            while (i < n && META.matcher(rows[i]).matches()) i++;
            check(i + 1 < n);
            String from = name(rows[i++], "--- ", "a/"), to = name(rows[i++], "+++ ", "b/");
            String file = from == null ? to : from;
            String kind = from == null ? "create" : to == null ? "delete" : "modify";
            check(file != null && (from == null || to == null || from.equals(to)));
            check(git == null || git.equals("diff --git a/" + file + " b/" + file));
            check(seen.add(Normalizer.normalize(file, Normalizer.Form.NFC).toLowerCase(Locale.ROOT)));
            int index = 0, end = 0, delta = 0;
            boolean oldEof = false, newEof = false;
            do {
                check(i < n && hunks.size() < 4096 && !oldEof && !newEof);
                String header = rows[i++];
                var m = RANGE.matcher(header);
                check(m.matches());
                int oldStart = Integer.parseInt(m.group(1)), oldCount = Integer.parseInt(Objects.toString(m.group(2), "1"));
                int newStart = Integer.parseInt(m.group(3)), newCount = Integer.parseInt(Objects.toString(m.group(4), "1"));
                int start = offset(oldStart, oldCount);
                check(start >= end && start + delta >= 0 && offset(newStart, newCount) == start + delta);
                end = start + oldCount;
                delta += newCount - oldCount;
                var lines = new ArrayList<String>();
                int added = 0, removed = 0, context = 0;
                while (context + removed < oldCount || context + added < newCount) {
                    check(i < n && !rows[i].isEmpty());
                    String line = rows[i++];
                    switch (line.charAt(0)) {
                        case '+' -> added++;
                        case '-' -> removed++;
                        case ' ' -> context++;
                        default -> throw new IllegalArgumentException();
                    }
                    lines.add(line);
                    if (i < n && MARKER.equals(rows[i])) {
                        oldEof |= line.charAt(0) != '+';
                        newEof |= line.charAt(0) != '-';
                        check((!oldEof || removed + context == oldCount) && (!newEof || added + context == newCount));
                        lines.add(rows[i++]);
                    }
                }
                check(context + removed == oldCount && context + added == newCount && added + removed > 0);
                check(kind.equals("modify") || index == 0 && start == 0 && (from == null ? oldCount == 0 : newCount == 0));
                String body = String.join("\n", lines);
                var flags = new ArrayList<String>();
                if (added == 0) flags.add("PURE_DELETE");
                if (lines.size() > 500 || body.getBytes(UTF_8).length > 65536) flags.add("LARGE_HUNK");
                String id = file + "#" + index++ + ":" + sha(kind + "\n" + header + "\n" + body).substring(0, 8);
                hunks.add(new Hunk(id, file, kind, oldStart, oldCount, newStart, newCount, header,
                        List.copyOf(lines), added, removed, List.copyOf(flags)));
            } while (i < n && rows[i].startsWith("@@ "));
        }
        check(!hunks.isEmpty());
        return List.copyOf(hunks);
    }

    private static List<String> textLines(String text) {
        return text == null || text.isEmpty() ? List.of() : Arrays.asList(text.replace("\r\n", "\n").split("(?<=\n)"));
    }

    // Keep scoring unchanged. Review uses bounded LCS on the changed middle, with
    // one line of context on either side. Fall back to a single range over budget.
    static String candidateDiff(List<CodingService.Change> changes) {
        var out = new StringBuilder();
        long budget = 4_000_000;
        for (var change : changes) {
            String path = change.path();
            check(path.equals(name("--- a/" + path, "--- ", "a/")));
            var a = textLines(change.before());
            var b = textLines(change.after());
            int start = 0, endA = a.size(), endB = b.size();
            while (start < Math.min(endA, endB) && a.get(start).equals(b.get(start))) start++;
            check(start != endA || start != endB); // No mode-only or line-ending-only patches.
            while (endA > start && endB > start && a.get(endA-1).equals(b.get(endB-1))) { endA--; endB--; }
            out.append("--- ").append(change.before() == null ? "/dev/null" : "a/" + path).append('\n');
            out.append("+++ ").append(change.after() == null ? "/dev/null" : "b/" + path).append('\n');
            int m = endA - start, n = endB - start;
            long cells = (m + 1L) * (n + 1L);
            boolean split = m > 0 && n > 0 && cells <= budget;
            int[] lcs = split ? new int[(int) cells] : null;
            if (split) {
                budget -= cells;
                for (int i = m-1; i >= 0; i--) for (int j = n-1; j >= 0; j--) {
                    int k = i * (n+1) + j;
                    lcs[k] = a.get(start+i).equals(b.get(start+j)) ? 1 + lcs[k+n+2] : Math.max(lcs[k+1], lcs[k+n+1]);
                }
            }
            int i = start, j = start;
            while (i < endA || j < endB) {
                int fromA = Math.max(0, i-1), fromB = Math.max(0, j-1);
                var body = new StringBuilder();
                if (i > 0) append(body, ' ', a.get(i-1));
                while (i < endA || j < endB) {
                    int cell = split ? (i - start) * (n + 1) + j - start : 0;
                    if (split && i < endA && j < endB && a.get(i).equals(b.get(j))) {
                        if (i+1 < endA && j+1 < endB && a.get(i+1).equals(b.get(j+1))) break;
                        append(body, ' ', a.get(i++)); j++;
                    } else if (i < endA && (!split || j == endB || lcs[cell + n + 1] >= lcs[cell + 1])) {
                        append(body, '-', a.get(i++));
                    } else append(body, '+', b.get(j++));
                }
                if (i < a.size() && j < b.size()) { append(body, ' ', a.get(i++)); j++; }
                int old = i - fromA, next = j - fromB;
                out.append("@@ -").append(old == 0 ? fromA : fromA+1).append(',').append(old)
                        .append(" +").append(next == 0 ? fromB : fromB+1).append(',').append(next).append(" @@\n").append(body);
                check(out.length() <= 2_000_000);
                while (i < endA && j < endB && a.get(i).equals(b.get(j))) { i++; j++; }
            }
        }
        return out.toString();
    }
    private static void append(StringBuilder out, char sign, String line) {
        out.append(sign).append(line);
        if (!line.endsWith("\n")) out.append('\n').append(MARKER).append('\n');
    }

    private Source source(String project, Input input) throws IOException {
        try { UserContext.current(); }
        catch (IllegalStateException missing) { throw new ResponseStatusException(HttpStatus.UNAUTHORIZED); }
        coding.requireOwnedProject(project);
        check(input != null);
        if (input.diffText != null) {
            check(input.sessionId == null && input.turnId == null);
            return new Source(input.diffText, input.beforeContents);
        }
        check(input.sessionId != null && input.turnId != null && input.beforeContents == null);
        var changes = coding.sealedCandidate(project, input.sessionId, input.turnId);
        var before = new HashMap<String,String>();
        for (var change : changes) before.put(change.path(), change.before());
        return new Source(candidateDiff(changes), before);
    }
    private void audit(int count, boolean preview, boolean success) {
        events.publish(new AgentRuntimeEvent(null, null, null, UserContext.current().id(), AgentRuntimeEvent.Workspace.CODING,
                AgentRuntimeEvent.Stage.EXECUTION, preview ? AgentRuntimeEvent.EventType.HUNKS_PREVIEWED : AgentRuntimeEvent.EventType.HUNKS_PARSED,
                success ? AgentRuntimeEvent.Status.SUCCEEDED : AgentRuntimeEvent.Status.BLOCKED, System.currentTimeMillis(),
                Map.of("count", count, "applied", false)));
    }
    public Parsed parse(String project, Input input) throws IOException {
        var hunks = parseUnifiedDiffHunks(source(project, input).diff);
        audit(hunks.size(), false, true);
        return new Parsed(hunks);
    }
    private static boolean matches(Hunk h, List<String> lines) {
        int pos = offset(h.oldStart, h.oldCount);
        if (pos + h.oldCount > lines.size() || h.kind.equals("delete") && h.oldCount != lines.size()) return false;
        if (pos > 0 && h.oldCount == 0 && !lines.get(pos-1).endsWith("\n")) return false;
        for (int i = 0; i < h.lines.size(); i++) {
            String line = h.lines.get(i);
            boolean noEol = i + 1 < h.lines.size() && MARKER.equals(h.lines.get(i+1));
            if (noEol && !line.startsWith("-") && offset(h.oldStart, h.oldCount) + h.oldCount != lines.size()) return false;
            if (noEol) i++;
            if (!line.startsWith("+") && !lines.get(pos++).equals(line.substring(1) + (noEol ? "" : "\n"))) return false;
        }
        return true;
    }
    public Preview preview(String project, Input input) throws IOException {
        Source source = source(project, input);
        var hunks = parseUnifiedDiffHunks(source.diff);
        check(input.acceptedHunkIds != null);
        var ids = new LinkedHashSet<>(input.acceptedHunkIds);
        check(ids.size() == input.acceptedHunkIds.size() && !ids.contains(null));
        var conflicts = new ArrayList<String>();
        var patch = new StringBuilder();
        String current = null;
        List<String> lines = List.of();
        int delta = 0, selected = 0;
        boolean stale = false;
        for (Hunk h : hunks) {
            if (!ids.remove(h.hunkId)) continue;
            selected++;
            if (!h.filePath.equals(current)) {
                current = h.filePath;
                delta = 0;
                String before = source.before == null ? null : source.before.get(current);
                stale = source.before != null && ((before == null) != h.kind.equals("create"));
                if (input.expectedBeforeHashes != null) stale |= source.before == null || !input.expectedBeforeHashes.containsKey(current)
                        || !Objects.equals(input.expectedBeforeHashes.get(current), sha(before));
                lines = textLines(before);
                patch.append("--- ").append(h.kind.equals("create") ? "/dev/null" : "a/" + current).append('\n');
                patch.append("+++ ").append(h.kind.equals("delete") ? "/dev/null" : "b/" + current).append('\n');
            }
            if (stale || source.before != null && !matches(h, lines)) conflicts.add(h.hunkId);
            int target = offset(h.oldStart, h.oldCount) + delta + (h.newCount == 0 ? 0 : 1);
            String header = h.header.replaceFirst("\\+\\d+", "+" + target);
            patch.append(header).append('\n').append(String.join("\n", h.lines)).append('\n');
            delta += h.newCount - h.oldCount;
        }
        conflicts.addAll(ids);
        boolean ok = conflicts.isEmpty();
        audit(selected, true, ok);
        String text = ok ? patch.toString() : "";
        return new Preview(text, ok ? sha(text) : null, selected, hunks.size() - selected, !ok, List.copyOf(conflicts), "NO_EFFECT");
    }
}
