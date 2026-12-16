package com.yangbin.yangbinaiagent.rag;

import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

import static com.yangbin.yangbinaiagent.rag.CitationVerifier.*;

/** Deterministic attribution and explicit disagreements, not semantic NLI or a truth oracle. */
@Component
public class ClaimGroundingVerifier {
    public enum Status { SUPPORTED, PARTIAL, CONTRADICTED, UNSUPPORTED }
    public record ClaimVerdict(String claimText, List<String> citationIds, Status status, double supportScore,
                               List<String> unsupportedNumbers, List<String> misboundTableClaims,
                               List<String> contradictionDetails, int start, int end) {}
    public record SourceContradiction(String entityKey, String metricOrAspect, String sourceAId, String valueA,
                                      String sourceBId, String valueB, String kind) {}
    public record Report(List<ClaimVerdict> claims, List<SourceContradiction> crossDocumentContradictions,
                         Map<Status,Integer> counts, double faithfulnessScore, long durationMs) {}

    private record Clause(int start, int end, List<String> refs) {}
    private record Key(String entity, String aspect) {}
    private record Fact(Key key, String value, String canonical, String kind) {}
    private record Source(String id, EvidenceChunk chunk, Set<String> terms, List<Fact> facts,
                          Set<String> numbers, List<TableCell> cells) {}
    private record Observation(Source source, Fact fact) {}

    private static final Pattern BREAK = Pattern.compile(
            "[，；;]|(?<!\\d),|,(?!\\d)|但是|然而|但|并且|而且|同时|以及|因为|因此|所以|从而|且|而|并(?!非|未|不|发|行|联)|(?<=[0-9%％]|ms|启用|禁用|开启|关闭|\\])(?:和|与|、)|"
            + "\\b(?:and|but|whereas|while|because|therefore|so|however)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern POLARITY = Pattern.compile(
            "尚未启用|未启用|未开启|没有启用|不允许|未允许|禁止|禁用|关闭|停用|允许|启用|开启|"
            + "\\b(?:not\\s+(?:enabled|allowed)|disabled|enabled|forbidden|prohibited|allowed)\\b");
    private static final Pattern ASPECT = Pattern.compile(
            "(?:p\\d{2,3}(?:\\s*(?:latency|延迟|时延))?|latency|accuracy|recall|cost|samples|throughput|qps|tps|"
            + "响应时间|吞吐量|准确率|召回率|可用性|可用率|成功率|错误率|命中率|延迟|时延|超时|成本|营收|价格|容量|上限|数量|配额)$");
    private static final Pattern COPULA = Pattern.compile("(?:\\bis|\\bwas|为|是|达到|等于|[:=]|的|已|被){1,3}$");
    private static final Pattern STATUS_COLUMN = Pattern.compile("状态|status|enabled|开关");
    private final CitationVerifier citations;

    public ClaimGroundingVerifier(CitationVerifier citations) { this.citations = citations; }

    public Report verify(String answer, List<EvidenceChunk> chunks) {
        long started = System.nanoTime();
        var sources = index(chunks);
        var claims = new ArrayList<ClaimVerdict>();
        var counts = new EnumMap<Status,Integer>(Status.class);
        for (Status status : Status.values()) counts.put(status, 0);
        String text = Objects.requireNonNullElse(answer, "");
        for (var bounds : citations.sentences(text)) {
            var clauses = clauses(text, bounds[0], bounds[1]);
            // A closing citation covers earlier unmarked clauses, never another sentence.
            List<String> next = List.of();
            for (int i = clauses.size() - 1; i >= 0; i--) {
                var clause = clauses.get(i);
                if (!clause.refs.isEmpty()) next = clause.refs;
                else clauses.set(i, new Clause(clause.start, clause.end, next));
            }
            List<String> previous = List.of();
            String subject = "";
            for (var clause : clauses) {
                if (!clause.refs.isEmpty()) previous = clause.refs;
                String raw = text.substring(clause.start, clause.end);
                String body = normalized(CITATION.matcher(raw).replaceAll(" ")).strip();
                if (body.isBlank()) continue;
                if (claims.size() >= 128) throw new IllegalArgumentException("Too many claims");
                String bound = inheritSubject(body, subject);
                var facts = extract(bound);
                if (!facts.isEmpty()) subject = facts.getLast().key.entity;
                var verdict = judge(clause, raw, bound, previous, facts, sources);
                claims.add(verdict);
                counts.merge(verdict.status, 1, Integer::sum);
            }
        }
        double score = claims.isEmpty() ? 0 : counts.get(Status.SUPPORTED) / (double) claims.size();
        var conflicts = conflicts(sources);
        return new Report(List.copyOf(claims), conflicts, Collections.unmodifiableMap(counts), score,
                (System.nanoTime() - started) / 1_000_000);
    }

    private static List<Clause> clauses(String text, int start, int end) {
        var result = new ArrayList<Clause>();
        var split = BREAK.matcher(text).region(start, end);
        while (split.find()) {
            addClause(result, text, start, split.start());
            start = split.end();
        }
        addClause(result, text, start, end);
        return result;
    }

    private static void addClause(List<Clause> out, String text, int start, int end) {
        var refs = new LinkedHashSet<String>();
        var matches = CITATION.matcher(text).region(start, end);
        int first = -1, last = -1, cursor = start;
        // Use original UTF-16 indices, even for fullwidth punctuation and supplementary characters.
        do {
            boolean found = matches.find();
            int stop = found ? matches.start() : end;
            while (cursor < stop) {
                char c = text.charAt(cursor);
                if (!Character.isWhitespace(c) && "。！？!?.".indexOf(c) < 0) {
                    if (first < 0) first = cursor;
                    last = cursor + 1;
                }
                cursor++;
            }
            if (!found) break;
            refs.add(matches.group(1));
            cursor = matches.end();
        } while (cursor < end);
        if (first >= 0) out.add(new Clause(first, last, List.copyOf(refs)));
    }

    private ClaimVerdict judge(Clause clause, String raw, String bound, List<String> refs, List<Fact> facts,
                               List<Source> sources) {
        var cited = new ArrayList<Source>();
        var positions = new HashSet<Integer>();
        var ids = new ArrayList<String>();
        boolean invalid = refs.isEmpty();
        for (String ref : refs) {
            int index;
            try { index = Integer.parseInt(ref) - 1; }
            catch (NumberFormatException ignored) { index = -1; }
            var source = index >= 0 && index < sources.size() ? sources.get(index) : null;
            if (source == null) { invalid = true; ids.add("[" + ref + "]"); }
            else if (positions.add(index)) { cited.add(source); ids.add(source.id); }
        }
        // A unit inherited from a table header need not be a lexical token (49 + ms vs 49ms).
        // Check numbers independently so shared digits cannot inflate lexical coverage either.
        var words = new StringBuilder(bound);
        var missing = new LinkedHashSet<String>();
        var numbers = numericOccurrences(bound);
        if (numbers.size() > 64) throw new IllegalArgumentException("Too many numeric values in a claim");
        for (var occurrence : numbers) {
            var n = occurrence.number();
            if (cited.stream().noneMatch(s -> s.numbers.contains(numberKey(n)))) missing.add(n.raw());
            for (int i = occurrence.start(); i < occurrence.end(); i++) words.setCharAt(i, ' ');
        }
        var cells = cited.stream().flatMap(s -> s.cells.stream()).toList();
        String lexical = words.toString();
        if (numbers.size() == 1 && !cells.isEmpty()) {
            // Avoid artificial Han bigrams spanning two cells (订单|库存 -> 单库).
            String head = label(lexical);
            for (var cell : cells) {
                if (cell.colKey().isBlank() || !head.endsWith(cell.colKey())) continue;
                String row = label(head.substring(0, head.length() - cell.colKey().length()));
                if (row.equals(cell.rowKey())) {
                    lexical = row + " " + cell.colKey();
                    break;
                }
            }
        }
        var terms = citations.terms(lexical);
        long hits = terms.stream().filter(t -> cited.stream().anyMatch(s -> s.terms.contains(t))).count();
        double coverage = terms.isEmpty() ? 0 : hits / (double) terms.size();
        var misbound = numbers.isEmpty() ? List.<String>of() : misboundCells(bound, cells);
        var details = new LinkedHashSet<>(misbound);
        int anchored = 0;
        for (Fact claim : facts) {
            boolean matched = false;
            boolean agrees = false;
            for (Source source : cited) for (Fact fact : source.facts) {
                if (!sameTarget(claim, fact)) continue;
                matched = true;
                if (claim.canonical.equals(fact.canonical)) agrees = true;
                else {
                    if (details.size() >= 64) throw new IllegalArgumentException("Too many conflicting values");
                    details.add(claim.kind + ": " + claim.key.entity + " " + claim.key.aspect + " "
                            + claim.value + " vs " + source.id + ": " + fact.value);
                }
            }
            if (matched) anchored++;
            if (matched && !agrees && claim.kind.equals("NUMERIC")) missing.add(claim.value);
        }
        Status status;
        if (invalid) status = Status.UNSUPPORTED;
        else if (!details.isEmpty()) status = Status.CONTRADICTED;
        else if (coverage < 0.45 && anchored == 0) status = Status.UNSUPPORTED;
        else if (!missing.isEmpty() || coverage < 0.85 || anchored < facts.size()
                || (!numbers.isEmpty() && anchored == 0)) status = Status.PARTIAL;
        else status = Status.SUPPORTED;
        return new ClaimVerdict(raw, List.copyOf(ids), status, coverage, List.copyOf(missing), misbound,
                List.copyOf(details), clause.start, clause.end);
    }

    public List<SourceContradiction> detectCrossDocumentContradictions(List<EvidenceChunk> chunks) {
        return conflicts(index(chunks));
    }

    private static boolean sameTarget(Fact claim, Fact evidence) {
        if (!evidence.kind.equals("TABLE")) return claim.kind.equals(evidence.kind) && claim.key.equals(evidence.key);
        if (claim.kind.equals("POLARITY")) {
            if (!Set.of("negative", "positive").contains(evidence.canonical)) return false;
            if (STATUS_COLUMN.matcher(evidence.key.aspect).matches() && claim.key.aspect.equals("enabled")
                    && claim.key.entity.equals(evidence.key.entity)) return true;
        }
        if (claim.key.equals(evidence.key)) return true;
        if (claim.kind.equals("NUMERIC") && !claim.key.aspect.equals("value")) return false;
        // Column names outside the prose metric vocabulary are still explicit table labels.
        String head = claim.key.entity;
        if (!head.endsWith(evidence.key.aspect)) return false;
        return label(head.substring(0, head.length() - evidence.key.aspect.length())).equals(evidence.key.entity);
    }

    private static boolean comparable(Fact a, Fact b) {
        return a.kind.equals(b.kind) || (a.kind.equals("TABLE") && b.kind.equals("NUMERIC"))
                || (b.kind.equals("TABLE") && a.kind.equals("NUMERIC"));
    }

    private static List<SourceContradiction> conflicts(List<Source> sources) {
        var seen = new LinkedHashMap<Key,List<Observation>>();
        var result = new LinkedHashSet<SourceContradiction>();
        for (Source source : sources) {
            if (source == null) continue;
            for (var fact : source.facts) {
                var observations = seen.computeIfAbsent(fact.key, k -> new ArrayList<>());
                for (var prior : observations) {
                    var a = prior.source;
                    if (a == source || a.id.equals(source.id) || (a.chunk.source() != null && !a.chunk.source().isBlank()
                            && a.chunk.source().equals(source.chunk.source()))) continue;
                    if (!comparable(prior.fact, fact) || prior.fact.canonical.equals(fact.canonical)) continue;
                    String kind = prior.fact.kind.equals("TABLE") ? "TABLE" : fact.kind;
                    result.add(new SourceContradiction(fact.key.entity, fact.key.aspect, a.id, prior.fact.value,
                            source.id, fact.value, kind));
                    if (result.size() > 1024) throw new IllegalArgumentException("Too many conflicts");
                }
                observations.add(new Observation(source, fact));
            }
        }
        return List.copyOf(result);
    }

    private List<Source> index(List<EvidenceChunk> chunks) {
        var result = new ArrayList<Source>();
        if (chunks == null) return result;
        int cellCount = 0;
        int factCount = 0;
        for (var chunk : chunks) {
            if (chunk == null || chunk.content() == null || chunk.content().isBlank()) {
                result.add(null); // Do not shift one-based citation positions.
                continue;
            }
            String id = chunk.id() == null || chunk.id().isBlank() ? String.valueOf(result.size() + 1) : chunk.id();
            var facts = new LinkedHashSet<Fact>();
            var numbers = new HashSet<String>();
            var cells = tableCells(chunk.content());
            cellCount += cells.size();
            if (cellCount > 2048) throw new IllegalArgumentException("Too many table cells");
            for (var cell : cells) {
                String value = cell.cellText().strip();
                if (value.isEmpty() || cell.colKey().isEmpty()) continue;
                var key = new Key(cell.rowKey(), cell.colKey());
                if (cell.numericValues().size() == 1) {
                    var n = cell.numericValues().getFirst();
                    numbers.add(numberKey(n));
                    facts.add(new Fact(key, numberKey(n), numberKey(n), "TABLE"));
                } else if (cell.numericValues().isEmpty()) {
                    var polarity = POLARITY.matcher(value);
                    facts.add(new Fact(key, value, polarity.find() ? sign(polarity.group()) : value, "TABLE"));
                }
            }
            for (var span : citations.sentences(chunk.content())) {
                String sentence = chunk.content().substring(span[0], span[1]);
                if (sentence.contains("|")) continue;
                String subject = "";
                for (var clause : clauses(sentence, 0, sentence.length())) {
                    var body = normalized(sentence.substring(clause.start, clause.end));
                    var parsed = extract(inheritSubject(body, subject));
                    facts.addAll(parsed);
                    if (!parsed.isEmpty()) subject = parsed.getLast().key.entity;
                }
            }
            factCount += facts.size();
            if (factCount > 4096) throw new IllegalArgumentException("Too many source facts");
            for (var occurrence : numericOccurrences(chunk.content())) numbers.add(numberKey(occurrence.number()));
            result.add(new Source(id, chunk, citations.terms(chunk.content()), List.copyOf(facts), numbers, cells));
        }
        return result;
    }

    private static String numberKey(NumericValue n) {
        String unit = unitKey(n.unit());
        String currency = currencyUnit(n.currency());
        return n.value() + (unit.equals(currency) ? "" : currency) + unit;
    }

    private static String inheritSubject(String body, String subject) {
        if (subject.isEmpty()) return body;
        var numbers = numericOccurrences(body);
        String head = numbers.isEmpty() ? body : label(body.substring(0, numbers.getFirst().start()));
        if (ASPECT.matcher(head).matches() || body.matches("(?:已|被)?(?:未启用|禁用|启用|关闭|开启|允许|禁止).*"))
            return subject + " " + body;
        return body;
    }

    private static String label(String prefix) {
        return COPULA.matcher(prefix.strip()).replaceFirst("").strip();
    }

    private static List<Fact> extract(String body) {
        var facts = new ArrayList<Fact>();
        int start = 0;
        String subject = "";
        for (var occurrence : numericOccurrences(body)) {
            String head = label(body.substring(start, occurrence.start()));
            start = occurrence.end();
            var aspect = ASPECT.matcher(head);
            String metric = "value";
            if (aspect.find()) {
                metric = aspect.group().replaceFirst("^(p[0-9]{2,3}).*", "$1");
                head = label(head.substring(0, aspect.start()));
            }
            if (!head.isEmpty()) subject = head;
            if (subject.isEmpty() && !metric.equals("value")) { subject = metric; metric = "value"; }
            if (subject.isEmpty()) continue;
            var n = occurrence.number();
            facts.add(new Fact(new Key(subject, metric), n.raw(), numberKey(n), "NUMERIC"));
        }
        var polarity = POLARITY.matcher(body);
        if (polarity.find()) {
            String entity = label(body.substring(0, polarity.start()));
            String object = body.substring(polarity.end()).strip();
            String word = polarity.group();
            String aspect = word.matches(".*(?:允许|禁止|allowed|forbidden|prohibited)") ? "permission" : "enabled";
            if (entity.isBlank()) entity = object;
            else if (!object.isEmpty()) aspect += ":" + object;
            if (!entity.isBlank()) facts.add(new Fact(new Key(entity, aspect), word, sign(word), "POLARITY"));
        }
        return facts;
    }

    private static String sign(String word) {
        return word.matches("未启用|尚未启用|没有启用|未开启|不允许|未允许|禁止|禁用|关闭|停用|disabled|forbidden|prohibited|not\\s+.*")
                ? "negative" : "positive";
    }
}
