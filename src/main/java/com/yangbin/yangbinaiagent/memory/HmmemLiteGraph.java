package com.yangbin.yangbinaiagent.memory;

import java.util.*;
import java.util.regex.Pattern;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Deterministic, transient graph over ACTIVE memory. Never writes the schema-1 store. */
public final class HmmemLiteGraph {
    public enum Relation { ENTITY, TEMPORAL, CAUSAL, SEMANTIC }
    public record Node(String id, String key, String kind, int version, List<String> entities, String supersededBy) {}
    public record Edge(String from, String to, Relation relation, double weight) {}
    public record QueryGateProfile(String mode, double hop1Gain, double hop2Gain, double temporalBoost,
                                   double causalBoost, List<String> matchedSignals) {}
    public record AdaptiveRankResult(List<RankedItem> items, QueryGateProfile gate) {}
    public record EvidenceSummary(String excerpt, String sourceType, String factTime) {}
    public record Consolidation(String candidateId, String reasonType, String keepItemId, String archiveItemId,
                                Integer keepVersion, Integer archiveVersion, String reason, List<String> entities,
                                EvidenceSummary leftEvidence, EvidenceSummary rightEvidence) {
        public Consolidation(String id, String type, String keep, String archive, Integer kv, Integer av, String reason, List<String> entities) {
            this(id,type,keep,archive,kv,av,reason,entities,null,null);
        }
    }
    public record HealthSummary(int activeNodeCount, int obsoleteCount, int conflictCount, int redundantCount) {}
    public record Summary(List<Node> nodes, List<Edge> edges, int nodeCount, int edgeCount,
                          List<Consolidation> consolidations, Map<String,Integer> relationCounts, HealthSummary healthSummary) {
        public Summary(List<Node> nodes, List<Edge> edges, int nodeCount, int edgeCount) {
            this(nodes, edges, nodeCount, edgeCount, List.of(), countRelations(edges), new HealthSummary(nodeCount, 0, 0, 0));
        }
    }
    public record RankedItem(MemoryService.Item item, double anchorScore, double score, String supersededBy,
                             int hopDepth, String viaNodeId, List<String> evidencePath) {
        public RankedItem(MemoryService.Item item, double anchorScore, double score, String supersededBy) {
            this(item, anchorScore, score, supersededBy, 0, null, List.of(item.id));
        }
    }
    private record Entry(MemoryService.Item item, Map<String,Integer> terms, Set<String> entities, Set<String> keyTerms, String family, boolean causal, boolean update, java.time.Instant time, int length, String normalizedKey) {}
    // Preserve parallel relation channels: selecting a maximum before routing loses causal/temporal signals.
    private record Neighbor(int index, double weight, EnumSet<Relation> channels) {
        boolean twoHopAllowed() { return weight >= .80; }
        double routed(QueryGateProfile gate) {
            double best = weight;
            if (channels.contains(Relation.ENTITY)) best = Math.max(best, Math.sqrt(gate.causalBoost()));
            if (channels.contains(Relation.CAUSAL)) best = Math.max(best, gate.causalBoost());
            if (channels.contains(Relation.TEMPORAL)) best = Math.max(best, gate.temporalBoost());
            return best;
        }
    }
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
    private static final Pattern UPDATE = Pattern.compile("(?i)改为|已切换|废弃|迁移[到至]|更新为|替换为|replaced|migrated|supersed|switched|updated to");
    private static final Pattern CLAIM_VALUE = Pattern.compile("(?i)(?:migrated\\s+to|switched\\s+to|updated\\s+to|replaced\\s+(?:by|with)|改为|已切换[为至到]?|迁移[到至]|更新为|替换为|\\buses?\\s+|\\busing\\s+|使用|采用|设置为|\\bequals?\\s+|\\bis\\s+)\\s*([\\p{L}\\p{N}_./:-]+)");
    private static final Pattern NEGATIVE = Pattern.compile("(?i)\\b(?:disabled|disable|false|forbidden|prohibited|not|never|no|without|cannot|can't|won't|don't|doesn't)\\b|禁用|禁止|不允许|不得|不可|不应|无需|不能|没有|不启用|未启用");
    private static final Pattern NUMERIC_VALUE = Pattern.compile("(?i)(?<![\\p{L}\\p{N}_])(?:[<>]=?|[≤≥])?\\s*[+-]?\\d+(?:\\.\\d+)?(?:ms|mb|gb|s|%)?(?![\\p{L}\\p{N}_])");
    private static final Set<String> STOP = Set.of("the","and","for","with","from","this","that","what","which","how","are","was","has","have","must","should","because","use","uses","using","requires","required","service","dependency","constraint","current","previous","new","old","项目","我们","因为","导致","需要","必须","使用","改为","当前","更新");
    private static final Pattern REASON_QUERY = Pattern.compile("为什么|因为|导致|影响|依赖|原因|链路|因果|关联|(?i:\\b(?:why|because|impacts?|chain|depends?|dependencies|dependency|causes?|caused|effects?)\\b)");
    private static final Pattern TIME_QUERY = Pattern.compile("目前|最新|现在|历史|之前|当前|变更|迁移|更新|改为|(?i:\\b(?:latest|current|migrated|changed|previous|history|updated|now)\\b)");
    private static final QueryGateProfile STATIC = new QueryGateProfile("static", .35, .12, 1, 1, List.of());
    private static final QueryGateProfile ONE = new QueryGateProfile("oneHop", .35, 0, 1, 1, List.of());
    private volatile Snapshot cached;

    private static QueryGateProfile route(String query, Snapshot graph) {
        String text = Objects.toString(query, "");
        String normalized = normalize(text);
        boolean exact = !normalized.isEmpty() && graph.entries().stream().anyMatch(e -> normalized.equals(e.normalizedKey()));
        boolean temporal = TIME_QUERY.matcher(text).find();
        boolean causal = REASON_QUERY.matcher(text).find();
        boolean linked = !exact && entities(text.replaceAll("[和与及、]", " ")).size() >= 2;
        var signals = new ArrayList<String>(); // closed labels only; never copy private query substrings
        if (exact) signals.add("exactKey");
        if (temporal) signals.add("timeCue");
        if (causal) signals.add("causalCue");
        if (linked) signals.add("multipleEntities");
        if (exact || !(temporal || causal || linked)) {
            if (!exact) signals.add("lookupDefault");
            return new QueryGateProfile("directLookup", .16, .015, 1, 1, List.copyOf(signals));
        }
        if (temporal) return new QueryGateProfile("temporalUpdate", .38, causal || linked ? .26 : .09,
                1.6, causal || linked ? 1.25 : 1, List.copyOf(signals));
        return new QueryGateProfile("causalMultiHop", .46, .34, 1, 1.3, List.copyOf(signals));
    }

    public AdaptiveRankResult rankAdaptive(String query, List<MemoryService.Item> items) {
        Snapshot graph = snapshot(items);
        var gate = route(query, graph);
        return new AdaptiveRankResult(rank(query, items, graph, gate), gate);
    }

    public Summary analyze(List<MemoryService.Item> items) { return snapshot(items).summary(); }
    /** Read-only suggestions. Execution must separately validate project, status and both current versions. */
    public List<Consolidation> detectConsolidations(List<MemoryService.Item> items) { return analyze(items).consolidations(); }

    public List<RankedItem> rank(String query, List<MemoryService.Item> items) {
        return rank(query, items, snapshot(items), STATIC);
    }

    /** Paired ablation: the same anchors, graph and obsolete-fact guards with only hop 2 disabled. */
    public List<RankedItem> rankOneHop(String query, List<MemoryService.Item> items) {
        return rank(query, items, snapshot(items), ONE);
    }

    private List<RankedItem> rank(String query, List<MemoryService.Item> items, Snapshot graph, QueryGateProfile gate) {
        boolean direct = "directLookup".equals(gate.mode());
        boolean adaptive = gate != STATIC && gate != ONE;
        var latest = gate.temporalBoost() > 1 ? graph.entries().stream().filter(e -> !graph.superseded().containsKey(e.item().id))
                .map(Entry::time).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null) : null;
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
            if (direct) score *= normalizedQuery.equals(key) ? 1.6 : 1.12;
            anchors[index]=score;
        }
        double[] diffused=anchors.clone(),neighborMax=new double[anchors.length],hop2Max=new double[anchors.length];
        int[] firstSource=new int[anchors.length],secondSource=new int[anchors.length],secondVia=new int[anchors.length];
        Arrays.fill(firstSource,-1);Arrays.fill(secondSource,-1);Arrays.fill(secondVia,-1);
        // Never diffuse obsolete facts. Their lexical relevance may only be transferred to the
        // surviving correction below; this prevents a stale bridge from contaminating other facts.
        for (int index=0;index<anchors.length;index++) {
            if(anchors[index]<=0 || obsolete(graph,index))continue;
            for(Neighbor neighbor:graph.neighbors().get(index)) {
                int mid=neighbor.index();
                if(mid==index || obsolete(graph,mid))continue;
                double support=anchors[index]*neighbor.routed(gate);
                if(support>neighborMax[mid]) {neighborMax[mid]=support;firstSource[mid]=index;}
                if(gate.hop2Gain()==0 || !neighbor.twoHopAllowed())continue;
                for(Neighbor next:graph.neighbors().get(mid)) {
                    int target=next.index();
                    if(target==index || target==mid || obsolete(graph,target) || !next.twoHopAllowed())continue;
                    double secondSupport=support*next.routed(gate);
                    if(secondSupport>hop2Max[target]) {hop2Max[target]=secondSupport;secondSource[target]=index;secondVia[target]=mid;}
                }
            }
        }
        for(int index=0;index<anchors.length;index++)diffused[index]+=gate.hop1Gain()*neighborMax[index]+gate.hop2Gain()*hop2Max[index];
        // Relevance follows a correction, even when the obsolete wording is a better lexical match.
        // This is terminal: transferred evidence is never reused as a propagation seed.
        graph.superseded().forEach((old, replacement) -> {
            int from=graph.indices().get(old),to=graph.indices().get(replacement);
            if(diffused[from]>diffused[to]) {
                diffused[to]=diffused[from];
                // A terminal alias is not an edge from an obsolete node in adaptive evidence.
                firstSource[to]=adaptive ? -1 : from;
                secondSource[to]=-1;
            }
        });
        List<RankedItem> result = new ArrayList<>();
        for (int index=0;index<graph.entries().size();index++) {
            Entry entry=graph.entries().get(index);
            String id = entry.item().id, replacement = graph.superseded().get(id);
            double score = diffused[index];
            if (score > 0 && currentItems.containsKey(id)) {
                if (latest != null && entry.time() != null && replacement == null) {
                    double days = java.time.Duration.between(entry.time(), latest).toSeconds() / 86400d;
                    score *= 1 + (gate.temporalBoost() - 1) * Math.exp(-days / 30);
                }
                int depth = anchors[index]>0 ? 0 : firstSource[index]>=0 ? 1 : secondSource[index]>=0 ? 2 : 0;
                if (adaptive && secondSource[index]>=0 &&
                        gate.hop2Gain()*hop2Max[index] > Math.max(anchors[index], gate.hop1Gain()*neighborMax[index])) depth=2;
                String via=depth==0?null:graph.entries().get(depth==1?firstSource[index]:secondVia[index]).item().id;
                List<String> path=depth==0?List.of(id):depth==1?List.of(via,id):List.of(graph.entries().get(secondSource[index]).item().id,via,id);
                result.add(new RankedItem(currentItems.get(id), anchors[index], replacement == null ? score : score * .01, replacement,depth,via,path));
            }
        }
        result.sort(Comparator.comparing((RankedItem r) -> r.supersededBy() != null)
                .thenComparing(Comparator.comparingDouble(RankedItem::score).reversed())
                .thenComparing((RankedItem r) -> Objects.toString(r.item().updatedAt, ""), Comparator.reverseOrder())
                .thenComparing(r -> r.item().id));
        return List.copyOf(result);
    }

    private Snapshot snapshot(List<MemoryService.Item> items) {
        List<MemoryService.Item> active = (items == null ? List.<MemoryService.Item>of() : items).stream()
                .filter(Objects::nonNull).filter(i -> "ACTIVE".equals(i.status))
                .sorted(Comparator.comparing(i -> i.id)).toList();
        List<String> signature = new ArrayList<>();
        for (var i : active) Collections.addAll(signature, i.id, i.key, i.content, i.kind, Integer.toString(i.version), i.updatedAt, i.createdAt, i.factUpdatedAt, i.sourceType);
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
            int time = compareTime(a, b);
            if (time == 0) continue;
            Entry older = time < 0 ? a : b, newer = time < 0 ? b : a;
            if (sameTopic || keyShared > 0 && keyOverlap >= .6) edges.add(new Edge(older.item().id, newer.item().id, Relation.TEMPORAL, 1));
            if (Objects.equals(older.item().kind,newer.item().kind) &&
                    (sameTopic || newer.update() && shared > 0 && keyShared > 0 && keyOverlap >= .6)) {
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
        // Deduplicate relation channels by endpoint. Temporal links only flow old -> new;
        // entity/causal and sufficiently strong semantic links can be traversed both ways.
        Map<Integer,Map<Integer,Neighbor>> adjacency=new HashMap<>();
        for(Edge edge:edges) {
            int from=indices.get(edge.from()),to=indices.get(edge.to());
            addNeighbor(adjacency,from,to,edge.weight(),edge.relation());
            if(edge.relation()!=Relation.TEMPORAL)addNeighbor(adjacency,to,from,edge.weight(),edge.relation());
        }
        for(int i=0;i<entries.size();i++)neighbors.set(i,adjacency.getOrDefault(i,Map.of()).values().stream().sorted(Comparator.comparingInt(Neighbor::index)).toList());
        List<Node> nodes = entries.stream().map(e -> new Node(e.item().id, e.item().key, e.item().kind, e.item().version, e.entities().stream().sorted().toList(), superseded.get(e.item().id))).toList();
        List<Consolidation> consolidations=consolidations(entries,superseded,byId);
        HealthSummary health=new HealthSummary(nodes.size(),superseded.size(),
                (int)consolidations.stream().filter(c->"CONFLICTING_ACTIVE".equals(c.reasonType())).count(),
                (int)consolidations.stream().filter(c->"DUPLICATE_REDUNDANT".equals(c.reasonType())).count());
        Summary summary = new Summary(nodes, List.copyOf(edges), nodes.size(), edges.size(), consolidations, countRelations(edges), health);
        Snapshot built = new Snapshot(List.copyOf(entries), Collections.unmodifiableMap(superseded), Map.copyOf(df), Math.max(1d, (double) totalLength / Math.max(1, entries.size())), summary, Collections.unmodifiableList(signature), neighbors.stream().map(List::copyOf).toList(), Map.copyOf(indices));
        cached = built;
        return built;
    }

    private static int compareTime(Entry a, Entry b) {
        // Versions belong to individual records, not a global clock. Equal/unknown timestamps
        // cannot establish which of two different ACTIVE facts is the correction.
        return a.time()==null || b.time()==null ? 0 : a.time().compareTo(b.time());
    }
    private static java.time.Instant timestamp(MemoryService.Item item) {
        String factTime=item.factUpdatedAt;
        if(factTime==null||factTime.isBlank())factTime=Objects.toString(item.updatedAt,item.createdAt);
        try { return java.time.Instant.parse(factTime); }
        catch(RuntimeException malformed) { return null; }
    }

    private static boolean obsolete(Snapshot graph,int index) {
        return graph.superseded().containsKey(graph.entries().get(index).item().id);
    }

    private static void addNeighbor(Map<Integer,Map<Integer,Neighbor>> adjacency,int from,int to,double weight,Relation channel) {
        if(from==to)return;
        adjacency.computeIfAbsent(from,ignored->new TreeMap<>()).merge(to,new Neighbor(to,weight,EnumSet.of(channel)), (a,b)->{
            var channels = a.channels().clone();
            channels.add(channel);
            return new Neighbor(to,Math.max(a.weight(),b.weight()),channels);
        });
    }

    private static Map<String,Integer> countRelations(List<Edge> edges) {
        Map<String,Integer> counts=new LinkedHashMap<>();
        for(Relation relation:Relation.values())counts.put(relation.name(),0);
        for(Edge edge:edges)counts.merge(edge.relation().name(),1,Integer::sum);
        return Collections.unmodifiableMap(counts);
    }

    private static List<Consolidation> consolidations(List<Entry> entries,Map<String,String> superseded,Map<String,Entry> byId) {
        List<Consolidation> result=new ArrayList<>();
        superseded.forEach((old,current)->result.add(candidate("SUPERSEDED_OBSOLETE",byId.get(current),byId.get(old),
                "同主题旧事实已被时间更晚的新事实替代；确认后仅归档旧条目并保留历史。")));
        for(int i=0;i<entries.size();i++)for(int j=i+1;j<entries.size();j++) {
            Entry a=entries.get(i),b=entries.get(j);
            if(superseded.containsKey(a.item().id)||superseded.containsKey(b.item().id))continue;
            boolean sameTopic=!a.family().isBlank()&&a.family().equals(b.family());
            boolean linked=intersection(a.entities(),b.entities())>0;
            // Shared service names do not make database, timeout and rate-limit the same slot.
            // Non-identical families need near-identical topic wording before suggesting action.
            boolean compatibleTopic=sameTopic || linked&&topicOverlap(a,b)>=.80;
            if(compatibleTopic&&mutuallyExclusive(a,b)) {
                result.add(candidate("CONFLICTING_ACTIVE",a,b,
                        "同实体或主题存在互斥信号，且未建立明确替代关系；请核对两条记忆，不自动选择正确版本。"));
                continue;
            }
            Map<String,Integer> aBody=tokenize(a.item().content),bBody=tokenize(b.item().content);
            double lexical=overlap(aBody.keySet(),bBody.keySet());
            boolean exactBody=!aBody.isEmpty()&&normalize(a.item().content).equals(normalize(b.item().content));
            if(Objects.equals(a.item().kind,b.item().kind)&&lexical>=.80&&(compatibleTopic||linked&&exactBody)) {
                Entry keep=preferredDuplicate(a,b),archive=keep==a?b:a;
                result.add(candidate("DUPLICATE_REDUNDANT",keep,archive,
                        "同类型、同主题记忆的正文词法重叠达到 80%；确认后归档冗余条目，保留可追溯历史。"));
            }
        }
        result.sort(Comparator.comparing(Consolidation::reasonType).thenComparing(Consolidation::archiveItemId).thenComparing(Consolidation::keepItemId));
        return List.copyOf(result);
    }

    private static boolean mutuallyExclusive(Entry a,Entry b) {
        String left=normalize(a.item().content),right=normalize(b.item().content);
        if(left.equals(right))return false;
        // A missing positive keyword does not make "never" equivalent to an affirmative fact.
        // Compare whole negated clauses so changed scope/double negatives cannot become a
        // high-overlap archive recommendation. Uncertain paraphrases remain review-only.
        if(!negativeClauses(left).equals(negativeClauses(right)))return true;
        Set<String> leftNumbers=numericValues(left),rightNumbers=numericValues(right);
        if(!leftNumbers.isEmpty()&&!rightNumbers.isEmpty()&&!leftNumbers.equals(rightNumbers))return true;
        Set<String> leftValues=claimValues(left),rightValues=claimValues(right);
        // Explicit alternate values for one slot warrant review even without an update keyword.
        // Merely mentioning different properties or a shared technology never establishes conflict.
        return !leftValues.isEmpty()&&!rightValues.isEmpty()&&Collections.disjoint(leftValues,rightValues);
    }

    private static Set<String> claimValues(String content) {
        Set<String> values=new TreeSet<>();var matcher=CLAIM_VALUE.matcher(content);
        while(matcher.find())values.add(matcher.group(1).replaceAll("[.:/-]+$",""));
        return values;
    }

    private static Set<String> numericValues(String content) {
        Set<String> values=new TreeSet<>();var matcher=NUMERIC_VALUE.matcher(content);
        while(matcher.find())values.add(matcher.group().replaceAll("\\s+","").replace("+",""));return values;
    }

    private static List<String> negativeClauses(String content) {
        return Arrays.stream(content.split("[.!?;。！？；，,]+"))
                .map(String::strip).filter(clause->NEGATIVE.matcher(clause).find()).toList();
    }

    private static double topicOverlap(Entry a,Entry b) {
        return overlap(tokenize(a.family()).keySet(),tokenize(b.family()).keySet());
    }

    private static double overlap(Set<String> a,Set<String> b) {
        return (double)intersection(a,b)/Math.max(1,Math.max(a.size(),b.size()));
    }

    private static Entry preferredDuplicate(Entry a,Entry b) {
        int time=compareTime(a,b);if(time!=0)return time>0?a:b;
        if(a.item().version!=b.item().version)return a.item().version>b.item().version?a:b;
        return a.item().id.compareTo(b.item().id)<=0?a:b;
    }

    private static Consolidation candidate(String type,Entry keep,Entry archive,String reason) {
        Set<String> involved=new TreeSet<>(keep.entities());involved.addAll(archive.entities());
        List<String> entityList=List.copyOf(involved);
        String raw=type+"\n"+keep.item().id+"\n"+keep.item().version+"\n"+archive.item().id+"\n"+archive.item().version;
        String id;
        try {id=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));}
        catch(NoSuchAlgorithmException impossible){throw new IllegalStateException("SHA-256 unavailable",impossible);}
        boolean conflict="CONFLICTING_ACTIVE".equals(type);
        return new Consolidation("mc-"+id,type,keep.item().id,archive.item().id,keep.item().version,archive.item().version,reason,entityList,
                conflict ? evidence(keep) : null, conflict ? evidence(archive) : null);
    }

    private static EvidenceSummary evidence(Entry entry) {
        String text=Objects.toString(entry.item().content, "");
        String excerpt=text.codePointCount(0,text.length())<=160 ? text : text.substring(0,text.offsetByCodePoints(0,160))+"…";
        return new EvidenceSummary(excerpt,entry.item().sourceType,Objects.toString(entry.time(),null));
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
    static Map<String,Integer> tokenize(String text) {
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
