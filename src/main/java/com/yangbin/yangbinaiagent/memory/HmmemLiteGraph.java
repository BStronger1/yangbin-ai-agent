package com.yangbin.yangbinaiagent.memory;

import java.util.*;
import java.util.regex.Pattern;

/** Deterministic, transient graph over ACTIVE memory. Never writes the schema-1 store. */
public final class HmmemLiteGraph {
    public enum Relation { ENTITY, TEMPORAL, CAUSAL, SEMANTIC }
    public record Node(String id, String key, String kind, int version, List<String> entities, String supersededBy) {}
    public record Edge(String from, String to, Relation relation, double weight) {}
    public record Summary(List<Node> nodes, List<Edge> edges, int nodeCount, int edgeCount) {}
    public record RankedItem(MemoryService.Item item, double anchorScore, double score, String supersededBy) {}
    private record Entry(MemoryService.Item item, Map<String,Integer> terms, Set<String> entities, Set<String> keyTerms, String family, boolean causal, boolean update, java.time.Instant time, int length, String normalizedKey) {}
    private record Neighbor(int index, double weight) {}
    private record Snapshot(List<Entry> entries, Map<String,String> superseded, Map<String,Integer> frequencies, double meanLength, Summary summary, List<String> signature, List<List<Neighbor>> neighbors, Map<String,Integer> indices) {}
    private static final Pattern WORDS = Pattern.compile("[A-Za-z0-9_]+(?:[./:-][A-Za-z0-9_]+)*|[\\p{IsHan}]+");
    private static final Pattern QUOTED = Pattern.compile("[`\"“‘]([^`\"”’]{2,60})[`\"”’]");
    private static final Pattern NAMED_REFERENCE = Pattern.compile("(?i)\\b(?:depends on|dependency|service|uses|using|connects to)\\s+([a-z][a-z0-9_.-]{1,60})");
    private static final Pattern TECH_IDENTIFIER = Pattern.compile(".*(?:[a-z][A-Z]|[A-Z]{2}|[_./:-]|[A-Za-z]\\d).*");
    private static final Pattern CJK_ENTITY = Pattern.compile("[\\p{IsHan}]{0,6}(?:服务|系统|数据库|队列|缓存|存储|接口|网关|订单|账本|支付|配置|模块|项目)");
    private static final Pattern CAMEL = Pattern.compile("([a-z])([A-Z])");
    private static final Pattern PARTS = Pattern.compile("[\\s_./:\\-]+");
    private static final Pattern SPACE = Pattern.compile("\\s+");
    private static final Pattern FAMILY = Pattern.compile("(?i)(?:[._/ :\\-]+(?:old|new|previous|current|legacy|latest|v\\d+)|旧版|新版|历史|当前)$");
    private static final Set<String> TECH_NAMES = Set.of("redis","postgresql","postgres","mysql","mongodb","kafka","sqlite","docker","kubernetes","nginx","bwrap","onnx","java","python","spring","vue","react","elasticsearch");
    private static final Pattern CAUSAL = Pattern.compile("(?i)因为|导致|改为|迁移|废弃|替换为|because|caused|migrated|replaced");
    private static final Pattern UPDATE = Pattern.compile("(?i)改为|已切换|废弃|迁移到|更新为|替换为|replaced|migrated|supersed|switched|updated to");
    private static final Set<String> STOP = Set.of("the","and","for","with","from","this","that","what","which","how","are","was","has","have","must","should","because","use","uses","using","requires","required","service","dependency","constraint","current","previous","new","old","项目","我们","因为","导致","需要","必须","使用","改为","当前","更新");
    private volatile Snapshot cached;

    public Summary analyze(List<MemoryService.Item> items) { return snapshot(items).summary(); }

    public List<RankedItem> rank(String query, List<MemoryService.Item> items) {
        Snapshot graph = snapshot(items);
        Map<String,MemoryService.Item> currentItems = new HashMap<>();
        if(items!=null)for(var item:items)if(item!=null&&"ACTIVE".equals(item.status))currentItems.put(item.id,item);
        Set<String> queryTerms = tokenize(query).keySet();
        if (queryTerms.isEmpty()) return List.of();
        double[] anchors = new double[graph.entries().size()];
        String normalizedQuery = normalize(query);
        for (int index=0;index<graph.entries().size();index++) {
            Entry entry=graph.entries().get(index);
            double score = 0;
            for (String term : queryTerms) {
                int tf = entry.terms().getOrDefault(term, 0);
                if (tf == 0) continue;
                int df = graph.frequencies().getOrDefault(term, 0);
                double idf = Math.log(1 + (graph.entries().size() - df + .5) / (df + .5));
                score += idf * tf * 2.5 / (tf + 1.5 * (.25 + .75 * entry.length() / graph.meanLength()));
            }
            String key = entry.normalizedKey();
            if (!key.isBlank() && normalizedQuery.contains(key)) score += 8;
            anchors[index]=score;
        }
        double[] diffused=anchors.clone(),neighborMax=new double[anchors.length];
        // Structural duplicate relations share their maximum weight; only original anchors propagate.
        for (int index=0;index<anchors.length;index++) {
            if(anchors[index]<=0)continue;
            for(Neighbor neighbor:graph.neighbors().get(index))neighborMax[neighbor.index()]=Math.max(neighborMax[neighbor.index()],anchors[index]*neighbor.weight());
        }
        for(int index=0;index<anchors.length;index++)diffused[index]+=.35*neighborMax[index];
        // Relevance follows a correction, even when the obsolete wording is a better lexical match.
        graph.superseded().forEach((old, replacement) -> {int from=graph.indices().get(old),to=graph.indices().get(replacement);diffused[to]=Math.max(diffused[to],diffused[from]);});
        List<RankedItem> result = new ArrayList<>();
        for (int index=0;index<graph.entries().size();index++) {
            Entry entry=graph.entries().get(index);
            String id = entry.item().id, replacement = graph.superseded().get(id);
            double score = diffused[index];
            if (score > 0 && currentItems.containsKey(id)) result.add(new RankedItem(currentItems.get(id), anchors[index], replacement == null ? score : score * .01, replacement));
        }
        result.sort(Comparator.comparing((RankedItem r) -> r.supersededBy() != null)
                .thenComparing(Comparator.comparingDouble(RankedItem::score).reversed())
                .thenComparing((RankedItem r) -> Objects.toString(r.item().updatedAt, ""), Comparator.reverseOrder())
                .thenComparing(r -> r.item().id));
        return List.copyOf(result);
    }

    private Snapshot snapshot(List<MemoryService.Item> items) {
        List<MemoryService.Item> active = (items == null ? List.<MemoryService.Item>of() : items).stream()
                .filter(Objects::nonNull).filter(i -> "ACTIVE".equals(i.status)).toList();
        List<String> signature = new ArrayList<>();
        for (var i : active) Collections.addAll(signature, i.id, i.key, i.content, i.kind, Integer.toString(i.version), i.updatedAt, i.createdAt);
        Snapshot prior = cached;
        if (prior != null && prior.signature().equals(signature)) return prior;
        List<Entry> entries = new ArrayList<>();
        Map<String,Integer> df = new HashMap<>();
        int totalLength = 0;
        for (var item : active) {
            Map<String,Integer> terms = tokenize(item.key + " " + item.content);
            terms.keySet().forEach(t -> df.merge(t, 1, Integer::sum));
            int length=terms.values().stream().mapToInt(Integer::intValue).sum();totalLength += length;
            Set<String> entities = new LinkedHashSet<>(entities(item.key + " " + item.content));
            Set<String> keyTerms=keyEntities(item.key);entities.addAll(keyTerms);
            entries.add(new Entry(item, terms, entities, keyTerms, family(item.key), CAUSAL.matcher(Objects.toString(item.content, "")).find(), UPDATE.matcher(Objects.toString(item.content, "")).find(), timestamp(item), length, normalize(item.key)));
        }
        List<Edge> edges = new ArrayList<>();
        Map<String,String> superseded = new LinkedHashMap<>();
        Map<String,Entry> byId = new HashMap<>();
        Map<String,Integer> indices=new HashMap<>();List<List<Neighbor>> neighbors=new ArrayList<>();
        for(int index=0;index<entries.size();index++){indices.put(entries.get(index).item().id,index);neighbors.add(new ArrayList<>());}
        for (Entry a : entries) byId.put(a.item().id, a);
        for (int i = 0; i < entries.size(); i++) for (int j = i + 1; j < entries.size(); j++) {
            Entry a = entries.get(i), b = entries.get(j);
            int shared = intersection(a.entities(), b.entities());
            boolean sameTopic = !a.family().isBlank() && a.family().equals(b.family());
            int keyShared = intersection(a.keyTerms(), b.keyTerms());
            double keyOverlap = (double) keyShared / Math.max(1, Math.min(a.keyTerms().size(), b.keyTerms().size()));
            if (shared > 0) edges.add(new Edge(a.item().id, b.item().id, Relation.ENTITY, 1));
            if (shared > 0 && (a.causal() || b.causal())) edges.add(new Edge(a.item().id, b.item().id, Relation.CAUSAL, 1));
            double lexical = (double) intersection(a.terms().keySet(), b.terms().keySet()) / Math.max(1, Math.max(a.terms().size(), b.terms().size()));
            if (lexical >= .45) edges.add(new Edge(a.item().id, b.item().id, Relation.SEMANTIC, lexical));
            double weight=shared>0?1:lexical>=.45?lexical:0;
            if(weight>0){neighbors.get(i).add(new Neighbor(j,weight));neighbors.get(j).add(new Neighbor(i,weight));}
            int time = compareTime(a, b);
            if (time == 0) continue;
            Entry older = time < 0 ? a : b, newer = time < 0 ? b : a;
            if (sameTopic || keyShared > 0 && keyOverlap >= .6) edges.add(new Edge(older.item().id, newer.item().id, Relation.TEMPORAL, 1));
            if (sameTopic || newer.update() && shared > 0 && keyShared > 0 && keyOverlap >= .6) {
                String existing = superseded.get(older.item().id);
                if (existing == null || compareTime(byId.get(existing), newer) < 0) superseded.put(older.item().id, newer.item().id);
            }
        }
        // Collapse correction chains to the latest surviving fact.
        for (String id : new ArrayList<>(superseded.keySet())) {
            String target = superseded.get(id);
            Set<String> visited = new HashSet<>(Set.of(id));
            while (superseded.containsKey(target) && visited.add(target)) target = superseded.get(target);
            superseded.put(id, target);
        }
        List<Node> nodes = entries.stream().map(e -> new Node(e.item().id, e.item().key, e.item().kind, e.item().version, e.entities().stream().sorted().toList(), superseded.get(e.item().id))).toList();
        Summary summary = new Summary(nodes, List.copyOf(edges), nodes.size(), edges.size());
        Snapshot built = new Snapshot(List.copyOf(entries), Collections.unmodifiableMap(superseded), Map.copyOf(df), Math.max(1d, (double) totalLength / Math.max(1, entries.size())), summary, Collections.unmodifiableList(signature), neighbors.stream().map(List::copyOf).toList(), Map.copyOf(indices));
        cached = built;
        return built;
    }

    private static int compareTime(Entry a, Entry b) {
        int comparison=a.time().compareTo(b.time());
        return comparison != 0 ? comparison : Integer.compare(a.item().version, b.item().version);
    }
    private static java.time.Instant timestamp(MemoryService.Item item) {
        try { return java.time.Instant.parse(Objects.toString(item.updatedAt, item.createdAt)); }
        catch(RuntimeException malformed) { return java.time.Instant.EPOCH; }
    }
    private static String family(String key) {
        return FAMILY.matcher(normalize(key)).replaceAll("");
    }
    private static int intersection(Set<String> a, Set<String> b) {
        if (a.size() > b.size()) return intersection(b, a);
        int n = 0; for (String term : a) if (b.contains(term)) n++; return n;
    }
    private static Set<String> entities(String text) {
        Set<String> out = new LinkedHashSet<>();
        var words = WORDS.matcher(Objects.toString(text, ""));
        while (words.find()) {
            String raw = words.group(), lower = raw.toLowerCase(Locale.ROOT);
            if (Character.UnicodeScript.of(raw.codePointAt(0)) == Character.UnicodeScript.HAN) {
                // CJK entity phrases ending in an enterprise noun; avoid linking on arbitrary prose bigrams.
                var nouns = CJK_ENTITY.matcher(raw);
                while(nouns.find()) { String phrase=nouns.group(); if(phrase.length()>2)out.add(phrase); }
            } else if (TECH_IDENTIFIER.matcher(raw).matches() || TECH_NAMES.contains(lower)) {
                if (!STOP.contains(lower)) out.add(lower);
            }
        }
        var named = NAMED_REFERENCE.matcher(Objects.toString(text, ""));
        while(named.find()) if(!STOP.contains(named.group(1).toLowerCase(Locale.ROOT)))out.add(named.group(1).toLowerCase(Locale.ROOT));
        var quoted = QUOTED.matcher(Objects.toString(text, ""));
        while (quoted.find()) out.add(normalize(quoted.group(1)));
        return Collections.unmodifiableSet(out);
    }
    private static Set<String> keyEntities(String key) {
        Set<String> out=new LinkedHashSet<>(entities(key));
        String normalized=normalize(key); if(!normalized.isBlank())out.add(normalized);
        return out;
    }
    private static Map<String,Integer> tokenize(String text) {
        Map<String,Integer> out = new LinkedHashMap<>();
        var matcher = WORDS.matcher(Objects.toString(text, ""));
        while (matcher.find()) {
            String raw = matcher.group(), token = raw.toLowerCase(Locale.ROOT);
            if (Character.UnicodeScript.of(raw.codePointAt(0)) == Character.UnicodeScript.HAN) {
                for (int i = 0; i < token.length() - 1; i++) add(out, token.substring(i, i + 2));
                if (token.length() == 1) add(out, token);
            } else {
                add(out, token);
                for (String part : PARTS.split(CAMEL.matcher(raw).replaceAll("$1 $2").toLowerCase(Locale.ROOT))) if (!part.equals(token)) add(out, part);
            }
        }
        return out;
    }
    private static void add(Map<String,Integer> out, String term) { if (!term.isBlank() && !STOP.contains(term)) out.merge(term, 1, Integer::sum); }
    private static String normalize(String text) { return SPACE.matcher(Objects.toString(text, "").strip().toLowerCase(Locale.ROOT)).replaceAll(" "); }
}
