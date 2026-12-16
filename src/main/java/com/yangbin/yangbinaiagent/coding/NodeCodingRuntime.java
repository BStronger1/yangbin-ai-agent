package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import com.yangbin.yangbinaiagent.models.ModelProfileService;
import com.yangbin.yangbinaiagent.skills.SkillService;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

@Component
public class NodeCodingRuntime implements CodingRuntime {
    private final ObjectMapper json;
    private final String node, key, baseUrl, model, provider;
    @Value("${app.coding.api:${CODING_MODEL_API:openai-completions}}") private String systemApi="openai-completions";
    @Value("${app.coding.context-window:${CODING_CONTEXT_WINDOW:0}}") private int contextWindow=0;
    @Value("${app.coding.context-policy:${CODING_CONTEXT_POLICY:layered-v1}}") private String contextPolicy="layered-v1";
    @Value("${app.coding.long-term-memory:${CODING_LONG_TERM_MEMORY:on}}") private String longTermMemory="on";
    @Value("${app.coding.mutation-receipts-fix:${CODING_MUTATION_RECEIPTS_FIX:on}}") private String mutationReceiptsFix="on";
    @Value("${app.coding.test-lifecycle-fix:${CODING_TEST_LIFECYCLE_FIX:on}}") private String testLifecycleFix="on";
    @Value("${app.coding.visual.dynamic-enabled:${CODING_UI_VISUAL_DYNAMIC_ENABLED:false}}") private boolean visualDynamicEnabled;
    @Value("${app.coding.visual.allowed-ports:${CODING_UI_VISUAL_ALLOWED_PORTS:}}") private String visualAllowedPorts="";
    @Value("${app.coding.output-tokens:${CODING_OUTPUT_TOKENS:65536}}") private int outputTokens=65536;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private com.yangbin.yangbinaiagent.governance.ModelGovernance governance;
    @Value("${app.coding.mcp-config:${CODING_MCP_CONFIG:}}") private String mcpConfig="";
    @Value("${app.coding.a2a-config:${CODING_A2A_CONFIG:}}") private String a2aConfig="";
    private final Path entry;
    private final boolean enabled;
    private final long timeoutSeconds;
    private volatile Map<String,Object> sandbox=Map.of("available",false,"reason","Verified isolation has not been checked");
    @Value("${app.coding.probe-timeout-seconds:45}") private int probeTimeoutSeconds=45;
    private volatile long checkedAt; private volatile String runtimeProblem="";
    public NodeCodingRuntime(ObjectMapper json,
        @Value("${app.coding.enabled:${CODING_ENABLED:false}}") boolean enabled,
        @Value("${app.coding.node:${CODING_NODE:node}}") String node,
        @Value("${app.coding.entry:${CODING_ENTRY:coding-agent/src/main.mjs}}") String entry,
        @Value("${app.coding.api-key:${CODING_MODEL_API_KEY:}}") String key,
        @Value("${app.coding.base-url:${CODING_MODEL_BASE_URL:}}") String baseUrl,
        @Value("${app.coding.model:${CODING_MODEL_NAME:${CODING_MODEL_MODEL:}}}") String model,
        @Value("${app.coding.provider:${CODING_MODEL_PROVIDER:custom}}") String provider,
        @Value("${app.coding.timeout-seconds:900}") long timeoutSeconds,
        @Value("${app.model.api-key:}") String sharedKey,
        @Value("${app.model.base-url:}") String sharedBaseUrl,
        @Value("${app.model.name:}") String sharedModel) {
        this.json=json;this.enabled=enabled;this.node=node;this.entry=Path.of(entry).toAbsolutePath().normalize();
        this.key=key.isBlank()?sharedKey:key;
        String selectedBase=(baseUrl.isBlank()?sharedBaseUrl:baseUrl).strip();
        this.baseUrl=selectedBase.replaceAll("/+$","");this.model=(model.isBlank()?sharedModel:model).strip();this.provider=provider;this.timeoutSeconds=Math.max(10,Math.min(timeoutSeconds,3600));
    }
    @Override public ModelProfileService.Snapshot systemDestination() {
        if (baseUrl.isBlank() || model.isBlank()) throw new IllegalStateException("系统模型接收方尚未配置");
        var endpoint = java.net.URI.create(baseUrl);
        if (endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null)
            throw new IllegalStateException("系统模型地址无法安全展示");
        return new ModelProfileService.Snapshot("system","系统默认",provider,baseUrl,model,systemApi);
    }
    public Availability availability(){return availability(null);}
    public Availability availability(ModelProfileService.Resolved selected) {
        String effectiveKey=selected==null?key:selected.apiKey(),effectiveBase=selected==null?baseUrl:selected.snapshot().baseUrl(),effectiveModel=selected==null?model:selected.snapshot().model();
        String reason=!enabled?"管理员尚未启用 Coding Agent 运行时":!Files.isRegularFile(entry)?"Coding Agent 运行时未安装":effectiveKey.isBlank()||effectiveBase.isBlank()||effectiveModel.isBlank()?"管理员尚未配置 Coding Agent 专用模型":!Files.isDirectory(entry.getParent().getParent().resolve("node_modules"))?"Coding Agent 依赖尚未安装":"";
        if(reason.isEmpty())reason=probeRuntime();
        return new Availability(reason.isEmpty(),reason,effectiveModel);
    }
    public Map<String,Object> shellAvailability(){if(!enabled)return Map.of("available",false,"reason","Coding runtime is disabled");probeRuntime();return sandbox;}
    private synchronized String probeRuntime(){
        long now=System.currentTimeMillis();if(now-checkedAt<(runtimeProblem.isEmpty()?300000:10000))return runtimeProblem;
        Process process=null;sandbox=Map.of("available",false,"reason","Verified isolation is unavailable");runtimeProblem="Coding Agent 运行时检查失败，请检查 Node 版本和依赖";
        try{var probe=new ProcessBuilder(node,entry.toString(),"--check").directory(entry.getParent().getParent().toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);restrictEnvironment(probe);process=probe.start();
            if(process.waitFor(Math.clamp(probeTimeoutSeconds,5,90),TimeUnit.SECONDS)&&process.exitValue()==0){String output=new String(process.getInputStream().readNBytes(4096),StandardCharsets.UTF_8);var result=json.readTree(output);if(result.path("ok").asBoolean()){runtimeProblem="";if(result.path("sandbox").isObject())sandbox=json.convertValue(result.path("sandbox"),new TypeReference<Map<String,Object>>(){});}}
        }catch(Exception ignored){}finally{if(process!=null)kill(process);checkedAt=System.currentTimeMillis();}return runtimeProblem;
    }
    public void run(Request request,Consumer<Map<String,Object>> sink,BlockingQueue<Map<String,Object>> commands)throws Exception {
        var selected=request.model();if(!availability(selected).available())throw new IllegalStateException("Coding runtime unavailable");
        String activeKey=selected==null?key:selected.apiKey(),activeBase=selected==null?baseUrl:selected.snapshot().baseUrl(),activeModel=selected==null?model:selected.snapshot().model(),activeProvider=selected==null?provider:selected.snapshot().provider(),activeApi=selected==null?systemApi:selected.snapshot().api();
        ProcessBuilder builder=new ProcessBuilder(node,entry.toString()).directory(entry.getParent().getParent().toFile());
        restrictEnvironment(builder);
        builder.environment().put("CODING_GOVERNANCE_REQUIRED","true");
        builder.environment().put("CODING_CONTEXT_POLICY",contextPolicy);
        builder.environment().put("CODING_LONG_TERM_MEMORY",longTermMemory);
        if(!Set.of("on","off").contains(mutationReceiptsFix)||!Set.of("on","off").contains(testLifecycleFix))throw new IllegalArgumentException("Invalid Coding repair fix switch");
        builder.environment().put("CODING_MUTATION_RECEIPTS_FIX",mutationReceiptsFix);
        builder.environment().put("CODING_TEST_LIFECYCLE_FIX",testLifecycleFix);
        // Administrator-only configuration; request/tool input cannot open the loopback network boundary.
        builder.environment().put("CODING_UI_VISUAL_DYNAMIC_ENABLED",Boolean.toString(visualDynamicEnabled));
        builder.environment().put("CODING_UI_VISUAL_ALLOWED_PORTS",visualAllowedPorts);
        if(contextWindow>0)builder.environment().put("CODING_CONTEXT_WINDOW",Integer.toString(contextWindow));
        builder.environment().put("CODING_OUTPUT_CEILING",Integer.toString(Math.max(1,Math.min(governance==null?outputTokens:governance.codingOutputLimit(outputTokens),384000))));
        if(!a2aConfig.isBlank())builder.environment().put("CODING_A2A_CONFIG",a2aConfig);
        if(!mcpConfig.isBlank())builder.environment().put("CODING_MCP_CONFIG",mcpConfig);
        builder.environment().put("CODING_MODEL_API_KEY",activeKey);builder.environment().put("CODING_MODEL_BASE_URL",activeBase);
        builder.environment().put("CODING_MODEL_NAME",activeModel);builder.environment().put("CODING_MODEL_MODEL",activeModel);builder.environment().put("CODING_MODEL_PROVIDER",activeProvider);
        builder.environment().put("CODING_MODEL_REASONING_EFFORT",selected==null?"":java.util.Objects.toString(selected.snapshot().reasoningEffort(),""));
        builder.environment().put("CODING_MODEL_API",activeApi);builder.environment().put("CODING_MODEL_ALLOW_PRIVATE",Boolean.toString(selected==null||selected.allowPrivate()));
        builder.redirectError(ProcessBuilder.Redirect.DISCARD); // provider/process errors must not expose secrets
        Process process=builder.start();
        var timer=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"coding-timeout");t.setDaemon(true);return t;});
        timer.schedule(()->kill(process),timeoutSeconds,TimeUnit.SECONDS);
        try(var writer=new BufferedWriter(new OutputStreamWriter(process.getOutputStream(),StandardCharsets.UTF_8));var reader=new BufferedReader(new InputStreamReader(process.getInputStream(),StandardCharsets.UTF_8));var knowledge=new KnowledgeRequests(request.knowledgeSearch(),writer,timer);var externalMcp=new ExternalMcpRequests(json,request.externalMcpCall(),writer,timer);var skills=new SkillRequests(request.skillLookup(),writer,timer)) {
            // Persist worker identity before sending start; restart recovery must not race an orphan.
            java.nio.file.Files.createDirectories(request.sessionDir());
            Path worker=request.sessionDir().resolve("worker.json");
            try(var channel=java.nio.channels.FileChannel.open(worker,java.nio.file.StandardOpenOption.CREATE,java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,java.nio.file.StandardOpenOption.WRITE)){
                channel.write(java.nio.ByteBuffer.wrap(json.writeValueAsBytes(Map.of("pid",process.pid()))));channel.force(true);
            }
            Thread commandWriter=Thread.ofVirtual().start(()->{
                try{while(process.isAlive()){
                    var command=commands.poll(1,TimeUnit.SECONDS);if(command==null)continue;
                    if("cancel".equals(command.get("type"))){knowledge.close();externalMcp.close();skills.close();timer.schedule(()->kill(process),3,TimeUnit.SECONDS);}
                    synchronized(writer){writer.write(json.writeValueAsString(command));writer.newLine();writer.flush();}
                }}catch(Exception ignored){kill(process);}
            });
            boolean started=false,completed=false;
            try{
                String line;
                while((line=readBoundedLine(reader,2_000_000))!=null){
                    Map<String,Object> item=json.readValue(line,new TypeReference<>(){});
                    if("ready".equals(item.get("type"))&&!started){
                        var start=new LinkedHashMap<String,Object>();start.put("id",request.sessionId());start.put("type","start");start.put("sessionId",request.sessionId());start.put("workspace",request.workspace().toString());start.put("sessionDir",request.sessionDir().toString());start.put("prompt",request.prompt());start.put("approvalMode",request.approvalMode());start.put("allowShell",request.allowShell());addVision(start,request,activeProvider,activeModel);if(request.execution()!=null)start.put("execution",request.execution());if(request.memoryFile()!=null)start.put("memoryFile",request.memoryFile().toString());
                        start.put("hostCapabilities",Map.of("knowledgeSearch",request.knowledgeSearch()!=null,"externalMcpCall",request.externalMcpCall()!=null,"skillLookupSupported",request.skillLookup()!=null));
                        synchronized(writer){writer.write(json.writeValueAsString(start));writer.newLine();writer.flush();}started=true;
                    }else if("knowledge_search".equals(item.get("type"))&&started){
                        knowledge.submit(item);
                    }else if("knowledge_search_cancel".equals(item.get("type"))){
                        knowledge.cancel(Objects.toString(item.get("requestId"),""));
                    }else if("external_mcp_call".equals(item.get("type"))&&started){
                        externalMcp.submit(item);
                    }else if("external_mcp_cancel".equals(item.get("type"))){
                        externalMcp.cancel(Objects.toString(item.get("requestId"),""));
                    }else if("skill_lookup".equals(item.get("type"))&&started){
                        skills.submit(item);
                    }else if("skill_lookup_cancel".equals(item.get("type"))){
                        skills.cancel(Objects.toString(item.get("requestId"),""));
                    }else if("event".equals(item.get("type"))&&item.get("event") instanceof Map<?,?> raw){
                        @SuppressWarnings("unchecked") Map<String,Object> event=(Map<String,Object>)raw;
                        // Literal configured key is redacted even if a malicious model echoes it.
                        String safe=json.writeValueAsString(event);if(!activeKey.isEmpty())safe=com.yangbin.yangbinaiagent.models.SecretRedactor.redact(safe,activeKey);
                        sink.accept(json.readValue(safe,new TypeReference<>(){}));
                    }else if("response".equals(item.get("type"))&&Objects.equals(item.get("id"),request.sessionId())){
                        if(!Boolean.TRUE.equals(item.get("ok")))throw new IOException("Coding runtime failed");completed=true;break;
                    }
                }
                if(!completed)throw new IOException("Coding runtime interrupted");
            }finally{commandWriter.interrupt();knowledge.close();externalMcp.close();skills.close();kill(process);}
        }finally{timer.shutdownNow();kill(process);if(!process.waitFor(10,TimeUnit.SECONDS))throw new IOException("Coding worker termination not confirmed");}
    }
    /** Local instruction lookup is asynchronous and cancellable; it never grants executable capabilities. */
    private final class SkillRequests implements AutoCloseable {
        private final SkillLookupHandler handler;
        private final BufferedWriter writer;
        private final ScheduledExecutorService timer;
        private final ExecutorService executor=new ThreadPoolExecutor(0,4,30,TimeUnit.SECONDS,new SynchronousQueue<>(),Thread.ofVirtual().name("coding-skills-",0).factory());
        private final ExecutorService responses=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8),Thread.ofVirtual().name("coding-skills-response-",0).factory());
        private final ConcurrentMap<String,Lookup> pending=new ConcurrentHashMap<>();
        private volatile boolean closed;
        private final class Lookup {
            final String id;
            final java.util.concurrent.atomic.AtomicBoolean done=new java.util.concurrent.atomic.AtomicBoolean();
            volatile boolean cancelled;
            volatile Future<?> task,deadline;
            Lookup(String id){this.id=id;}
            void finish(boolean ok,Object result){
                if(!done.compareAndSet(false,true))return;
                if(deadline!=null)deadline.cancel(false);
                if(closed){pending.remove(id,this);return;}
                send(id,ok,result,this);
            }
            void cancel(){cancelled=true;done.set(true);pending.remove(id,this);if(deadline!=null)deadline.cancel(false);if(task!=null)task.cancel(true);}
        }
        SkillRequests(SkillLookupHandler handler,BufferedWriter writer,ScheduledExecutorService timer){this.handler=handler;this.writer=writer;this.timer=timer;}
        void submit(Map<String,Object> item){
            String id=Objects.toString(item.get("requestId"),"");
            if(closed||!id.matches("[A-Za-z0-9_-]{1,80}")||pending.containsKey(id))return;
            if(handler==null){send(id,false,"当前宿主不支持技能查询",null);return;}
            final String query,skillId;final int limit;
            try {
                query=SkillService.lookupParameter(item.get("query"),1024,false);
                skillId=SkillService.lookupParameter(item.get("skillId"),80,true);
                Object value=item.getOrDefault("limit",5);
                if(!(value instanceof Number number)||!Double.isFinite(number.doubleValue())||number.doubleValue()!=number.intValue()||number.intValue()<1||number.intValue()>8)throw new IllegalArgumentException();
                limit=number.intValue();
            }catch(IllegalArgumentException invalid){send(id,false,"技能查询参数无效",null);return;}
            Lookup call=new Lookup(id);if(pending.putIfAbsent(id,call)!=null)return;
            try {
                call.deadline=timer.schedule(()->{call.finish(false,"技能查询超时");if(call.task!=null)call.task.cancel(true);},8,TimeUnit.SECONDS);
                call.task=executor.submit(()->{try{if(!call.done.get())call.finish(true,boundedSkillHits(handler.lookup(query,skillId,limit),limit));}catch(Exception ignored){call.finish(false,"技能查询暂不可用，请稍后重试");}});
                if(call.done.get())call.task.cancel(true);
            }catch(RejectedExecutionException full){call.finish(false,"技能查询繁忙，请稍后重试");}
        }
        void cancel(String id){Lookup call=pending.get(id);if(call!=null)call.cancel();}
        private void send(String id,boolean ok,Object result,Lookup call){
            var response=new LinkedHashMap<String,Object>();response.put("type","skill_lookup_result");response.put("requestId",id);response.put("ok",ok);response.put(ok?"hits":"error",result);
            if(ok)response.put("notice",SkillService.LOOKUP_NOTICE);
            try{responses.execute(()->{
                try{synchronized(writer){if(!closed&&(call==null||!call.cancelled)){writer.write(json.writeValueAsString(response));writer.newLine();writer.flush();}}}catch(IOException ignored){}
                finally{if(call!=null)pending.remove(id,call);}
            });}catch(RejectedExecutionException ignored){if(call!=null)pending.remove(id,call);/* The worker has an independent deadline. */}
        }
        @Override public void close(){closed=true;pending.values().forEach(Lookup::cancel);pending.clear();executor.shutdownNow();responses.shutdownNow();}
    }
    static List<Map<String,Object>> boundedSkillHits(Map<String,Object> result,int limit){
        if(limit<1||limit>8||result==null||!(result.get("hits") instanceof List<?> raw))throw new IllegalArgumentException("Invalid skill response");
        var hits=new ArrayList<Map<String,Object>>();
        for(Object value:raw){
            if(hits.size()>=limit)break;
            if(!(value instanceof Map<?,?> hit)||!(hit.get("id") instanceof String id)||!id.matches("[A-Za-z0-9_-]{1,80}")||!(hit.get("source") instanceof String source)||!Set.of("built-in","private").contains(source))continue;
            hits.add(Map.of("id",id,"name",SkillService.safeLookupText(hit.get("name"),80),"category","general",
                "summary",SkillService.safeLookupText(hit.get("summary"),300),"instructionsExcerpt",SkillService.safeLookupText(hit.get("instructionsExcerpt"),1200),"source",source));
        }
        return List.copyOf(hits);
    }
    /** Bounded host queries must not block stdout consumption, task cancellation, or the turn deadline. */
    private final class KnowledgeRequests implements AutoCloseable {
        private final KnowledgeSearchHandler handler;
        private final BufferedWriter writer;
        private final ScheduledExecutorService timer;
        private final ExecutorService executor=new ThreadPoolExecutor(0,4,30,TimeUnit.SECONDS,new SynchronousQueue<>(),Thread.ofVirtual().name("coding-knowledge-",0).factory());
        // A stalled child's stdin must never block the scheduler that enforces its hard deadline.
        private final ExecutorService responses=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8),Thread.ofVirtual().name("coding-knowledge-response-",0).factory());
        private final ConcurrentMap<String,Query> pending=new ConcurrentHashMap<>();
        private volatile boolean closed;
        private final class Query {
            final String id;
            final java.util.concurrent.atomic.AtomicBoolean done=new java.util.concurrent.atomic.AtomicBoolean();
            volatile Future<?> task,deadline;
            Query(String id){this.id=id;}
            void finish(boolean ok,Object result){
                if(!done.compareAndSet(false,true))return;
                pending.remove(id,this);if(deadline!=null)deadline.cancel(false);
                if(!closed)send(id,ok,result);
            }
            void cancel(){if(done.compareAndSet(false,true)){pending.remove(id,this);if(deadline!=null)deadline.cancel(false);}if(task!=null)task.cancel(true);}
        }
        KnowledgeRequests(KnowledgeSearchHandler handler,BufferedWriter writer,ScheduledExecutorService timer){this.handler=handler;this.writer=writer;this.timer=timer;}
        void submit(Map<String,Object> item){
            String id=Objects.toString(item.get("requestId"),"");
            if(closed||!id.matches("[A-Za-z0-9_-]{1,80}"))return;
            if(handler==null){send(id,false,"当前宿主不支持知识库查询");return;}
            final String query,modality,mode;final int topK;
            try{
                if(!(item.get("query") instanceof String text)||text.isBlank()||text.length()>1024||text.chars().anyMatch(c->c<32||c==127))throw new IllegalArgumentException();
                query=text.strip();Object count=item.getOrDefault("topK",5);
                if(!(count instanceof Number number)||!Double.isFinite(number.doubleValue())||number.doubleValue()!=number.intValue()||number.intValue()<1||number.intValue()>10)throw new IllegalArgumentException();
                topK=number.intValue();Object filter=item.getOrDefault("modality","all");
                if(!(filter instanceof String value)||!Set.of("all","text","table","figure","ocr_page").contains(value))throw new IllegalArgumentException();
                modality=value;
                Object requested=item.getOrDefault("mode","hybrid");
                if(!(requested instanceof String m)||!Set.of("hybrid","bm25").contains(m))throw new IllegalArgumentException();
                mode=m;
            }catch(IllegalArgumentException invalid){send(id,false,"知识库查询参数无效");return;}
            Query call=new Query(id);if(pending.putIfAbsent(id,call)!=null)return;
            try{
                call.deadline=timer.schedule(()->{call.finish(false,"知识库查询超时");if(call.task!=null)call.task.cancel(true);},8,TimeUnit.SECONDS);
                call.task=executor.submit(()->{try{
                    if(call.done.get())return;
                    var raw=handler instanceof ModeAwareKnowledgeSearch search?search.search(query,topK,modality,mode):handler.search(query,topK,modality);
                    var result=new LinkedHashMap<String,Object>();
                    result.put("hits",boundedKnowledgeHits(raw,topK));
                    if(raw.get("retrievalMode") instanceof String selected&&Set.of("hybrid_rrf","bm25_fallback").contains(selected)
                        &&raw.get("rerankApplied") instanceof Boolean reranked&&raw.get("latencyMs") instanceof Long latency&&latency>=0){
                        result.put("retrievalMode",selected);result.put("rerankApplied",reranked);result.put("latencyMs",latency);
                    }
                    call.finish(true,result);
                }catch(Exception ignored){call.finish(false,"知识库查询暂不可用，请稍后重试");}});
                if(call.done.get())call.task.cancel(true);
            }catch(RejectedExecutionException full){call.finish(false,"知识库查询繁忙，请稍后重试");}
        }
        void cancel(String id){Query call=pending.get(id);if(call!=null)call.cancel();}
        private void send(String id,boolean ok,Object result){
            var response=new LinkedHashMap<String,Object>();response.put("type","knowledge_search_result");response.put("requestId",id);response.put("ok",ok);
            if(ok&&result instanceof Map<?,?> data)data.forEach((k,v)->response.put(k.toString(),v));
            else response.put("error",result);
            try{responses.execute(()->{try{synchronized(writer){if(!closed){writer.write(json.writeValueAsString(response));writer.newLine();writer.flush();}}}catch(IOException ignored){}});}catch(RejectedExecutionException ignored){/* Node's independent deadline degrades safely when the response queue is full. */}
        }
        @Override public void close(){closed=true;pending.values().forEach(Query::cancel);pending.clear();executor.shutdownNow();responses.shutdownNow();}
    }
    static List<Map<String,Object>> boundedKnowledgeHits(Map<String,Object> result,int topK){
        if(result==null||!(result.get("hits") instanceof List<?> raw))throw new IllegalArgumentException("Invalid knowledge response");
        var hits=new ArrayList<Map<String,Object>>();
        for(Object value:raw){
            if(hits.size()>=topK)break;
            if(!(value instanceof Map<?,?> hit))continue;
            var clean=new LinkedHashMap<String,Object>();
            clean.put("citation",knowledgeText(hit.get("citation"),80));clean.put("documentId",knowledgeText(hit.get("documentId"),128));clean.put("title",knowledgeText(hit.get("title"),120));
            String modality=knowledgeText(hit.get("modality"),16);clean.put("modality",Set.of("text","table","figure","ocr_page").contains(modality)?modality:"text");
            Object page=hit.get("pageNo");clean.put("pageNo",page instanceof Number n&&n.doubleValue()==n.intValue()&&n.intValue()>0?n.intValue():null);
            Object score=hit.get("score");clean.put("score",score instanceof Number n&&Double.isFinite(n.doubleValue())?n.doubleValue():0d);
            clean.put("excerpt",knowledgeText(hit.get("excerpt"),600));hits.add(clean);
        }
        return hits;
    }
    private static String knowledgeText(Object value,int limit){
        if(!(value instanceof String text))return "";
        String safe=text.replaceAll("[\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f\\x7f]","");int end=Math.min(safe.length(),limit);
        if(end>0&&end<safe.length()&&Character.isHighSurrogate(safe.charAt(end-1))&&Character.isLowSurrogate(safe.charAt(end)))end--;
        return safe.substring(0,end);
    }
    static void addVision(Map<String,Object> start,Request request,String provider,String model){
        var vision=request.vision();if(vision==null||vision.images().isEmpty())return;
        boolean supported=request.model()!=null&&request.model().visionSupported()!=null?request.model().visionSupported():com.yangbin.yangbinaiagent.models.ModelReasoning.visionSupported(provider,model);
        supported=supported&&vision.visionSupported();
        start.put("visionSupported",supported);start.put("images",vision.images());
        start.put("imageContext",vision.imageContext());
        // Defense in depth: never send image payloads to a text-only selected model.
        if(supported)start.put("imagePayloads",vision.imagePayloads());
    }
    /** Stop before allocating an unbounded child-process line. Reader buffering stays bounded too. */
    static String readBoundedLine(Reader reader,int limit)throws IOException {
        if(limit<1)throw new IllegalArgumentException("Invalid line limit");
        StringBuilder line=new StringBuilder(Math.min(limit,4096));
        int value;
        while((value=reader.read())!=-1){
            if(value=='\n')return line.toString();
            if(line.length()>=limit)throw new IOException("Runtime event too large");
            line.append((char)value);
        }
        return line.isEmpty()?null:line.toString();
    }
    private static void restrictEnvironment(ProcessBuilder builder){Map<String,String> inherited=new HashMap<>(builder.environment());builder.environment().clear();for(String name:List.of("PATH","Path","SystemRoot","WINDIR","TEMP","TMP","LANG","CODING_BWRAP"))if(inherited.containsKey(name))builder.environment().put(name,inherited.get(name));}
    private static void kill(Process process){process.descendants().forEach(ProcessHandle::destroyForcibly);process.destroyForcibly();}
}
