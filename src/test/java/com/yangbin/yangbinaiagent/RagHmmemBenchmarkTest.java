package com.yangbin.yangbinaiagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.memory.HmmemLiteGraph;
import com.yangbin.yangbinaiagent.memory.MemoryService;
import com.yangbin.yangbinaiagent.rag.CitationVerifier;
import com.yangbin.yangbinaiagent.rag.HybridRetrievalEngine;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.nio.file.*;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** Offline mechanism benchmark, not a claim about production embedding/model accuracy.
 * All retrieval functions consume text only; relevance IDs are used exclusively by the scorer.
 * The complete synthetic corpus, qrels, predictions and denominator definitions are exported.
 */
class RagHmmemBenchmarkTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Path OUTPUT = Path.of(System.getProperty("phase1.receipt.dir",
            "F:/llm-workspace/intern/experiments/rag-hmmem/runs/phase1_benchmark_20261130"));
    record Manual(String id, String filename, String domain, String text) {}
    record Question(String id, String group, String text, Set<String> relevant, Set<String> stale, List<MemoryService.Item> memories) {}
    record Prediction(String queryId, String group, String query, List<String> relevant, List<String> ranking,
                      double recallAt5, double hitAt3, double mrrAt5, Boolean rejectsStale, double durationMs) {}
    record Metrics(int queryCount, double recallAt5, double hitAt3, double mrrAt5,
                   double staleFactRejectionRate, Double citationPrecision, Double citationRecall,
                   double p50Ms, double p95Ms) {}

    static final String[][] PRODUCTS = {
        {"SandboxRunner","sandbox","bwrap","ERR_BWRAP_04","/api/ai/sandbox/check","sandbox.userns","隔离沙箱"},
        {"WorkspaceGuard","sandbox","filesystem","ERR_PATH_17","/api/ai/workspace/validate","workspace.read_only","工作目录"},
        {"ArtifactScanner","sandbox","artifact","ERR_ARCHIVE_08","/api/ai/artifacts/scan","archive.max_depth","归档扫描"},
        {"ProcessSupervisor","sandbox","process","ERR_CHILD_23","/api/ai/process/reap","process.grace_ms","进程回收"},
        {"NetworkFence","sandbox","egress","ERR_EGRESS_12","/api/ai/network/probe","network.allow_loopback","网络出口"},
        {"SmartRouterService","routing","router","ERR_ROUTE_41","/api/ai/router/status","router.shadow_only","模型路由"},
        {"ModelGateway","routing","gateway","ERR_TIMEOUT_504","/api/ai/models/probe","gateway.timeout_ms","模型网关"},
        {"QuotaScheduler","routing","quota","ERR_QUOTA_29","/api/ai/quota/reserve","quota.daily_limit","配额调度"},
        {"InferenceBatcher","routing","batch","ERR_BATCH_64","/api/ai/inference/batch","batch.max_wait_ms","批量推理"},
        {"FallbackPlanner","routing","fallback","ERR_FALLBACK_06","/api/ai/fallback/plan","fallback.max_attempts","降级计划"},
        {"RecallIndexer","retrieval","index","ERR_INDEX_31","/api/ai/knowledge/reindex","index.atomic_publish","索引更新"},
        {"EvidenceResolver","retrieval","citation","ERR_CITE_19","/api/ai/knowledge/verify-citations","citation.min_support","证据核验"},
        {"HybridSearch","retrieval","search","ERR_SEARCH_27","/api/ai/rag/search","rag.top_k","混合检索"},
        {"ChunkAssembler","retrieval","chunk","ERR_CHUNK_11","/api/ai/chunks/assemble","chunk.max_chars","结构切片"},
        {"DocumentImporter","retrieval","document","ERR_PARSE_45","/api/ai/documents/import","document.max_bytes","文档导入"},
        {"AuditLedger","governance","audit","ERR_AUDIT_33","/api/ai/audit/append","audit.flush_ms","审计账本"},
        {"CostAccountant","governance","cost","ERR_COST_09","/api/ai/cost/reconcile","cost.reserve_tokens","费用核算"},
        {"LatencyProfiler","governance","latency","ERR_TRACE_52","/api/ai/latency/summary","trace.sample_rate","延迟分析"},
        {"CanaryPolicy","governance","canary","ERR_CANARY_14","/api/ai/canary/check","canary.enabled","灰度策略"},
        {"ReleaseRegistry","governance","release","ERR_RELEASE_38","/api/ai/releases/verify","release.require_digest","发布核验"},
        {"MemoryJournal","memory","memory","ERR_MEMORY_22","/api/ai/memory/search","memory.max_bytes","长期记忆"},
        {"SessionRecovery","memory","session","ERR_SESSION_16","/api/ai/sessions/recover","session.persist_events","会话恢复"},
        {"EntityGraph","memory","entity","ERR_GRAPH_43","/api/ai/memory/graph","graph.active_only","实体关系"},
        {"CandidateReview","memory","candidate","ERR_CANDIDATE_18","/api/ai/memory/candidates","candidate.review_required","候选审核"},
        {"TombstoneStore","memory","forget","ERR_RETIRED_35","/api/ai/memory/forget","forget.keep_hashes","遗忘标记"}
    };

    static List<Manual> manuals() {
        List<Manual> docs = new ArrayList<>();
        for (int i=0;i<PRODUCTS.length;i++) {
            String[] p=PRODUCTS[i];
            String behavior=switch(i%5) {
                case 0 -> "先验证依赖状态，再提交操作；失败时保留上一版有效状态。";
                case 1 -> "只读探针通过后才能切换目标；超时应返回可重试状态并记录请求编号。";
                case 2 -> "按租户隔离处理队列；共享资源仅向明确授权的工作空间开放。";
                case 3 -> "使用有界队列控制峰值；达到上限后拒绝新增任务，避免无界内存增长。";
                default -> "每次变更保留版本和摘要；回滚时验证摘要一致后再恢复旧版本。";
            };
            String text="# "+p[0]+" 运维手册\n\n"+p[6]+"属于 "+p[1]+" 平台，模块负责 "+p[2]+"，版本 v0.4.2。\n\n"
                    +"## 故障处理 "+p[3]+"\n\n遇到 "+p[3]+" 时，检查 "+p[2]+" 的权限与配置。"+behavior
                    +"不要通过关闭校验绕过错误；恢复后用只读检查确认结果。\n\n"
                    +"```bash\nagentctl inspect --module "+p[2]+" --read-only\nagentctl diagnose --code "+p[3]+"\n```\n\n"
                    +"## 接口 "+p[4]+"\n\n请求 "+p[4]+" 返回 "+p[0]+" 的状态和版本。调用者必须具有当前 owner 的权限；"
                    +"返回 requestId、status 与 durationMs，不包含凭据。HTTP 409 表示版本冲突，503 表示暂时不可用。\n\n"
                    +"```json\n{\"module\":\""+p[2]+"\",\"version\":\"v0.4.2\",\"dryRun\":true}\n```\n\n"
                    +"## 配置与恢复\n\n配置键 `"+p[5]+"` 控制"+p[6]+"的边界。"+behavior
                    +"修改配置后应验证新版本并保留旧回执，禁止自动扩大授权范围。\n";
            docs.add(new Manual("manual-"+p[0],p[0]+".md",p[1],text));
        }
        return docs;
    }
    static List<Question> questions() {
        List<Question> questions=new ArrayList<>();
        for(int i=0;i<25;i++) {
            String[] p=PRODUCTS[i];
            String q=switch(i%5) {
                case 0 -> "出现 "+p[3]+" 应该如何排查和恢复？";
                case 1 -> "What is the recovery procedure for "+p[3]+"?";
                case 2 -> "线上报错 "+p[3]+"，允许绕过校验吗？";
                case 3 -> "诊断 "+p[3]+" 时需要执行什么只读命令？";
                default -> "Explain "+p[3]+" and safe rollback checks.";
            };
            questions.add(new Question("doc-error-"+i,"tech-doc",q,Set.of("manual-"+p[0]),Set.of(),List.of()));
            questions.add(new Question("doc-api-"+i,"tech-doc","调用 "+p[4]+" 返回哪些信息，权限和版本冲突怎么处理？",Set.of("manual-"+p[0]),Set.of(),List.of()));
        }
        for(int i=0;i<10;i++) {
            String[] p=PRODUCTS[i*2];
            String query=i%2==0?p[6]+"的配置 `"+p[5]+"` 修改后如何验证边界？":p[6]+"应该如何限制操作范围，以及确认变更后的状态？";
            questions.add(new Question("doc-config-"+i,"tech-doc",query,Set.of("manual-"+p[0]),Set.of(),List.of()));
        }
        String[] dependencies={"RedisLedger","PostgresPool","ObjectVault","EventQueue","LeaseCoordinator","PolicyCache"};
        for(int i=0;i<30;i++) {
            String service=PRODUCTS[i%25][0], dep=dependencies[i%6]+"Shard"+(i/6+1);
            List<MemoryService.Item> items=new ArrayList<>();
            items.add(item("anchor-"+i,service+".dependencies",service+" depends on "+dep+" because upstream availability gates execution.",1,"2026-10-01T00:00:00Z"));
            String rule=switch(i%5) {
                case 0 -> "Write operations require quorum acknowledgement before returning success.";
                case 1 -> "The connection pool has a hard ceiling of 24 sockets per tenant.";
                case 2 -> "Artifacts must retain their SHA256 digest throughout the retention interval.";
                case 3 -> "Consumers must persist the offset before acknowledging an event.";
                default -> "Lease renewal must finish within 8 seconds to avoid concurrent writers.";
            };
            items.add(item("constraint-"+i,dep+".constraint",dep+": "+rule,1,"2026-10-01T00:00:00Z"));
            for(int n=0;n<9;n++) items.add(item("note-"+i+"-"+n,"operations."+n,
                    "Deployment note "+n+": record runtime limits and operational constraints before approval for "+PRODUCTS[(i+n+2)%25][0]+".",1,"2026-10-01T00:00:00Z"));
            String q=switch(i%3) {
                case 0 -> "For "+service+", which operational constraints follow from its dependency?";
                case 1 -> service+" 的依赖有什么限制需要遵守？";
                default -> "Before deploying "+service+", retrieve the linked dependency requirement.";
            };
            questions.add(new Question("memory-hop-"+i,"memory-hop",q,Set.of("constraint-"+i),Set.of(),items));
        }
        String[] topics={"region","timeout","storage","concurrency","endpoint","retention"};
        String[] oldValues={"ap-southeast-1","120 seconds","local disk","64 workers","legacy gateway","7 days"};
        String[] newValues={"eu-west-2","20 seconds","object storage","12 workers","private gateway","30 days"};
        for(int i=0;i<30;i++) {
            String service=PRODUCTS[i%25][0],topic=topics[i%6];
            List<MemoryService.Item> items=new ArrayList<>();
            items.add(item("old-"+i,service+"."+topic+".old",service+" production "+topic+" policy runbook deployment setting: "+oldValues[i%6]+". Operators use this "+topic+" policy when deploying "+service+".",1,"2026-09-01T00:00:00Z"));
            items.add(item("current-"+i,service+"."+topic+".current","已切换 / migrated: "+newValues[i%6]+".",2,"2026-11-30T00:00:00Z"));
            for(int n=0;n<8;n++) items.add(item("history-"+i+"-"+n,"operations.note"+n,
                    "Production deployment policy review "+n+" documents runbook setting checks for "+PRODUCTS[(i+n+1)%25][0]+".",1,"2026-10-01T00:00:00Z"));
            questions.add(new Question("memory-update-"+i,"memory-temporal","What is the current "+service+" production "+topic+" policy runbook deployment setting?",Set.of("current-"+i),Set.of("old-"+i),items));
        }
        return questions;
    }
    static MemoryService.Item item(String id,String key,String text,int version,String timestamp) {
        var i=new MemoryService.Item();i.id=id;i.key=key;i.content=text;i.kind="CONSTRAINT";i.status="ACTIVE";
        i.version=version;i.createdAt=timestamp;i.updatedAt=timestamp;return i;
    }

    /** Fixed bilingual concept encoder. Identifier signal is weak, with deterministic noise;
     * this represents a semantic encoder's limitations, not a real embedding model. */
    static final class SemanticSimulator {
        static final List<List<String>> CONCEPTS=List.of(
                List.of("sandbox","bwrap","filesystem","artifact","process","egress","隔离","沙箱","归档","网络"),
                List.of("routing","router","gateway","quota","batch","fallback","模型","路由","推理","配额"),
                List.of("retrieval","index","citation","search","chunk","document","检索","文档","证据","切片"),
                List.of("governance","audit","cost","latency","canary","release","审计","费用","延迟","灰度","发布"),
                List.of("memory","session","entity","candidate","forget","记忆","会话","实体","遗忘"),
                List.of("error","recovery","diagnose","错误","故障","报错","排查","诊断","恢复","rollback"),
                List.of("api","endpoint","request","接口","调用","返回","权限","conflict"),
                List.of("config","configuration","配置","边界","验证","policy"));
        static double[] vector(String text) {
            String lower=text.toLowerCase(Locale.ROOT);
            double[] v=new double[64];
            for(int i=0;i<CONCEPTS.size();i++) for(String term:CONCEPTS.get(i)) if(lower.contains(term)) v[i]+=1;
            for(String token:HybridRetrievalEngine.tokenize(text)) {
                if(token.length()<2) continue;
                double signal=token.matches(".*(?:[0-9_/.-]).*")?.035:.09;
                int hash=token.hashCode();v[8+Math.floorMod(hash,56)]+=signal*(hash%2==0?1:-1);
            }
            Random noise=new Random(20261130L+text.hashCode());
            for(int i=0;i<v.length;i++) v[i]+=noise.nextGaussian()*.035;
            double norm=Math.sqrt(Arrays.stream(v).map(x->x*x).sum());
            for(int i=0;i<v.length;i++) v[i]/=Math.max(1e-12,norm);
            return v;
        }
        static double similarity(double[] a,double[] b) {double x=0;for(int i=0;i<a.length;i++)x+=a[i]*b[i];return x;}
    }

    static List<String> flat(String query,List<MemoryService.Item> items,Map<String,Set<String>> index) {
        Set<String> terms=new HashSet<>(HybridRetrievalEngine.tokenize(query));
        return items.stream().filter(i->"ACTIVE".equals(i.status)).sorted(Comparator
                .comparingDouble((MemoryService.Item i)-> {
                    Set<String> words=index.get(i.id);
                    return terms.stream().filter(words::contains).count();
                }).reversed().thenComparing(i->i.id)).limit(5).map(i->i.id).toList();
    }
    static Prediction score(Question q,List<String> ranking,double ms) {
        // Preserve the five actual retrieval slots: repeated chunks from one document still consume ranks.
        List<String> top=ranking.stream().limit(5).toList();
        double recall=(double)top.stream().distinct().filter(q.relevant()::contains).count()/q.relevant().size();
        double hit=top.stream().limit(3).anyMatch(q.relevant()::contains)?1:0;
        double rr=0;for(int i=0;i<top.size();i++)if(q.relevant().contains(top.get(i))){rr=1d/(i+1);break;}
        Boolean rejection=q.stale().isEmpty()?null:!top.isEmpty()&&q.relevant().contains(top.getFirst())&&top.stream().noneMatch(q.stale()::contains);
        return new Prediction(q.id(),q.group(),q.text(),q.relevant().stream().sorted().toList(),top,recall,hit,rr,rejection,ms);
    }
    static Metrics metrics(List<Prediction> rows,Double precision,Double recall) {
        double[] timings=rows.stream().mapToDouble(Prediction::durationMs).sorted().toArray();
        var temporal=rows.stream().filter(r->r.rejectsStale()!=null).toList();
        return new Metrics(rows.size(),rows.stream().mapToDouble(Prediction::recallAt5).average().orElse(0),
                rows.stream().mapToDouble(Prediction::hitAt3).average().orElse(0),rows.stream().mapToDouble(Prediction::mrrAt5).average().orElse(0),
                temporal.isEmpty()?0:temporal.stream().filter(r->r.rejectsStale()).count()/(double)temporal.size(),
                precision,recall,percentile(timings,.5),percentile(timings,.95));
    }
    static double percentile(double[] values,double q){double pos=(values.length-1)*q;int lo=(int)pos,hi=(int)Math.ceil(pos);return values[lo]+(values[hi]-values[lo])*(pos-lo);}

    @Test void reproducibleFourTierEnterpriseBenchmark() throws Exception {
        List<Manual> docs=manuals();List<Question> questions=questions();
        assertThat(docs).hasSize(25);assertThat(questions).hasSize(120);
        assertThat(questions.stream().map(Question::text).distinct()).hasSize(120);
        var metricCheck=score(new Question("metric-check","test","irrelevant",Set.of("gold"),Set.of(),List.of()),List.of("noise","noise","noise","gold","gold"),0);
        assertThat(metricCheck.mrrAt5()).isEqualTo(.25);assertThat(metricCheck.hitAt3()).isZero();assertThat(metricCheck.recallAt5()).isEqualTo(1);
        HybridRetrievalEngine engine=new HybridRetrievalEngine();List<Document> chunks=new ArrayList<>();
        for(var doc:docs){var parts=engine.chunkDocument(doc.id(),doc.filename(),doc.text(),"public");engine.upsertDocument(doc.id(),parts);chunks.addAll(parts);}
        Map<String,double[]> vectors=new HashMap<>();for(var c:chunks)vectors.put(c.getId(),SemanticSimulator.vector(c.getText()));
        Map<String,HmmemLiteGraph> graphs=new HashMap<>();Map<String,Set<String>> flatIndex=new HashMap<>();
        for(var q:questions)if(!q.memories().isEmpty()) {
            graphs.put(q.id(),new HmmemLiteGraph());
            for(var item:q.memories())flatIndex.put(item.id,new HashSet<>(HybridRetrievalEngine.tokenize(item.key+" "+item.content)));
        }
        List<String> tiers=List.of("T1_pure_dense","T2_hybrid_bm25_dense_rrf","T3_hybrid_rrf_plus_rerank","T4_full_hybrid_rerank_plus_hmmem_lite");
        Map<String,List<Prediction>> predictions=new LinkedHashMap<>();
        // Two unmeasured warm-up sweeps per mode. Measured sweeps include text encoding and full candidate selection.
        for(int warm=0;warm<2;warm++) for(int tier=0;tier<4;tier++) for(var q:questions)retrieve(q,tier,engine,chunks,vectors,graphs,flatIndex);
        for(int tier=0;tier<4;tier++) {
            List<Prediction> rows=new ArrayList<>();
            for(var q:questions) {
                long begin=System.nanoTime();List<String> ranking=retrieve(q,tier,engine,chunks,vectors,graphs,flatIndex);
                double elapsed=(System.nanoTime()-begin)/1_000_000d;rows.add(score(q,ranking,elapsed));
            }
            predictions.put(tiers.get(tier),rows);
        }
        var verifier=new CitationVerifier();int tp=0,fp=0,fn=0,tn=0;List<Map<String,Object>> citationRows=new ArrayList<>();
        for(int i=0;i<40;i++) {
            String[] product=PRODUCTS[i%20];String content=product[0]+" uses "+product[5]+" to enforce owner isolation and preserve audit records.";
            String answer;
            if(i<10)answer=content+" [资料1]";
            else if(i<20)answer="Owner isolation and audit records are enforced by "+product[0]+" using "+product[5]+" [1].";
            else if(i%2==0)answer=List.of("Anonymous visitors can download all credentials", "The cluster runs in an underwater datacenter",
                    "Customer invoices are settled exclusively in gold", "All binary artifacts are licensed under a patent monopoly",
                    "Nightly snapshots are automatically mailed to competitors", "Every incident grants permanent root access",
                    "The optimizer has proven quantum acceleration", "The team approved unlimited unencrypted exports",
                    "User passwords are published on a public dashboard", "Billing records are deleted every Tuesday").get((i-20)/2)+" [资料1].";
            else answer=product[0]+" preserves audit records [资料"+(i+10)+"].";
            var report=verifier.verify(answer,List.of(new CitationVerifier.EvidenceChunk("evidence-"+i,product[0]+".md",content)));
            boolean predicted=report.citedSentenceCount()>0&&report.supportedSentenceCount()==report.citedSentenceCount()&&report.invalidCitations().isEmpty();
            boolean expected=i<20;if(expected&&predicted)tp++;else if(expected)fn++;else if(predicted)fp++;else tn++;
            citationRows.add(Map.of("answer",answer,"expectedGrounded",expected,"predictedGrounded",predicted,"report",report));
        }
        double precision=tp/(double)Math.max(1,tp+fp),recall=tp/(double)Math.max(1,tp+fn);
        Map<String,Metrics> summary=new LinkedHashMap<>();Map<String,Object> groups=new LinkedHashMap<>();
        for(String tier:tiers) {
            boolean full=tier.equals(tiers.getLast());var rows=predictions.get(tier);
            summary.put(tier,metrics(rows,full?precision:null,full?recall:null));
            Map<String,Metrics> perGroup=new LinkedHashMap<>();for(String g:List.of("tech-doc","memory-hop","memory-temporal"))perGroup.put(g,metrics(rows.stream().filter(r->r.group().equals(g)).toList(),null,null));
            groups.put(tier,perGroup);
        }
        Files.createDirectories(OUTPUT);
        byte[] corpus=JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(new TreeMap<>(Map.of("manuals",docs,"questions",questions)));
        Files.write(OUTPUT.resolve("corpus.json"),corpus);
        Map<String,Object> receipt=new LinkedHashMap<>();receipt.put("benchmark","RAG-HMMEM-001 Phase 1");receipt.put("date","2026-11-30");
        receipt.put("corpusSha256",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(corpus)));
        receipt.put("corpusKind","deterministic sanitized synthetic enterprise mechanism benchmark; no production/model accuracy claim");
        receipt.put("queryCount",120);receipt.put("techDocQueries",60);receipt.put("memoryHopQueries",30);receipt.put("memoryTemporalQueries",30);receipt.put("documentCount",25);receipt.put("chunkCount",chunks.size());
        receipt.put("paidApiCalls",0);receipt.put("randomSeed",20261130);receipt.put("javaVersion",System.getProperty("java.version"));
        receipt.put("protocol",Map.of("dense","fixed bilingual concept vectors + weak hashed lexical signal + deterministic Gaussian noise, no qrels/query IDs",
                "memoryBaseline","preindexed flat unique-token overlap over ACTIVE items; unchanged T1/T2/T3 isolates graph contribution",
                "memoryScope","60 independent project/session scenarios; each query sees its entire scoped item pool",
                "timing","two full warm-up sweeps; single measured sweep; includes query encoding, all dense scoring, fusion/rerank or cached graph rank; excludes indexing and JSON I/O",
                "recallAt5","fraction of qrel document/item IDs in the actual five returned chunk/item slots; duplicate document chunks consume ranks; macro average over 120 queries",
                "staleFactRejectionRate","30 temporal queries: current fact first AND no stale item anywhere in top5",
                "citationMetrics","binary supported-claim precision/recall over 20 grounded positives and 20 unsupported/out-of-range negatives; null when verifier ablated",
                "p95Ms","linearly interpolated percentile across 120 measured query durations, not a cold-start or network SLA"));
        receipt.put("tiers",summary);receipt.put("groups",groups);receipt.put("predictions",predictions);
        receipt.put("citationSuite",Map.of("count",40,"truePositive",tp,"falsePositive",fp,"falseNegative",fn,"trueNegative",tn,"results",citationRows));
        JSON.writerWithDefaultPrettyPrinter().writeValue(OUTPUT.resolve("report.json").toFile(),receipt);
        System.out.println("Tier | Recall@5 | Hit@3 | MRR@5 | Stale rejection | Citation P/R | P50/P95 ms");
        summary.forEach((name,m)->System.out.printf(Locale.ROOT,"%s | %.4f | %.4f | %.4f | %.4f | %s/%s | %.3f/%.3f%n",name,m.recallAt5(),m.hitAt3(),m.mrrAt5(),m.staleFactRejectionRate(),m.citationPrecision(),m.citationRecall(),m.p50Ms(),m.p95Ms()));
        assertThat(summary.get(tiers.get(1)).recallAt5()).isGreaterThan(summary.get(tiers.getFirst()).recallAt5()+.03);
        assertThat(summary.get(tiers.get(2)).mrrAt5()).isGreaterThan(summary.get(tiers.get(1)).mrrAt5());
        assertThat(summary.get(tiers.getLast()).mrrAt5()).isGreaterThan(summary.get(tiers.get(2)).mrrAt5()+.10);
        assertThat(summary.get(tiers.getLast()).staleFactRejectionRate()).isEqualTo(1);
        assertThat(precision).isGreaterThanOrEqualTo(.90);assertThat(recall).isGreaterThanOrEqualTo(.90);
        summary.values().forEach(m->assertThat(m.p95Ms()).isLessThan(30d));
    }

    static List<String> retrieve(Question q,int tier,HybridRetrievalEngine engine,List<Document> chunks,
                                  Map<String,double[]> vectors,Map<String,HmmemLiteGraph> graphs,Map<String,Set<String>> flatIndex) {
        if(!q.memories().isEmpty()) {
            if(tier<3)return flat(q.text(),q.memories(),flatIndex);
            return graphs.get(q.id()).rank(q.text(),q.memories()).stream().filter(r->r.supersededBy()==null).limit(5).map(r->r.item().id).toList();
        }
        double[] queryVector=SemanticSimulator.vector(q.text());
        List<Document> dense=chunks.stream().map(d->Document.builder().id(d.getId()).text(d.getText()).metadata(d.getMetadata())
                .score(SemanticSimulator.similarity(queryVector,vectors.get(d.getId()))).build())
                .sorted(Comparator.comparingDouble((Document d)->d.getScore()).reversed().thenComparing(Document::getId)).limit(12).toList();
        var mode=switch(tier){case 0->HybridRetrievalEngine.Mode.DENSE_ONLY;case 1->HybridRetrievalEngine.Mode.HYBRID_RRF;default->HybridRetrievalEngine.Mode.HYBRID_RRF_RERANK;};
        return engine.search(q.text(),"admin",5,mode,dense).stream().map(h->h.document().getMetadata().get("documentId").toString()).toList();
    }
}
