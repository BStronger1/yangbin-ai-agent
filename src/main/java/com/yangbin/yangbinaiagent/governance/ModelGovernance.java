package com.yangbin.yangbinaiagent.governance;

import com.yangbin.yangbinaiagent.inference.InferenceSlaService;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.metadata.*;
import org.springframework.ai.chat.prompt.*;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Single-instance, durable admission ledger. No prompts, keys, endpoints or exception bodies are stored. */
@Service
public class ModelGovernance {
    @org.springframework.beans.factory.annotation.Autowired(required=false) private TaskTraceStore traceStore;
    private InferenceSlaService inferenceSla;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setInferenceSla(InferenceSlaService service) { inferenceSla = service; }
    private final Map<String, InferenceSlaService.Observation> inFlightPrefixes = new java.util.concurrent.ConcurrentHashMap<>();
    private void observePrefix(Lease lease, String model, Prompt prompt) {
        if (inferenceSla == null) return;
        try { inFlightPrefixes.put(lease.traceId(), inferenceSla.observe(lease.owner(), model, prompt)); }
        catch (RuntimeException ignored) { /* Optional telemetry cannot strand an admitted lease. */ }
    }
    public void setTraceStore(TaskTraceStore traceStore) { this.traceStore = traceStore; }
    public record Limits(int accountConcurrency,int globalConcurrency,int dailyRequests,long dailyTokens,int outputTokens) {}
    public record Lease(String traceId,String owner,String day) {}
    public record LatencyProfile(int sampleCount,int ttftSampleCount,int tpotSampleCount,int routerSampleCount,
                                 Long p50DurationMs,Long p95DurationMs,Long p50TtftMs,Long p95TtftMs,
                                 Double avgTpotMs,Double avgRouterLatencyMs) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Event(String traceId,String requestId,String provider,String model,String status,long startedAt,long durationMs,
                        long reservedTokens,Long inputTokens,Long outputTokens,long chargedTokens,String costStatus,
                        Long ttftMs,Double tpotMs,Double routerLatencyMs) {
        public Event(String traceId,String requestId,String provider,String model,String status,long startedAt,long durationMs,
                     long reservedTokens,Long inputTokens,Long outputTokens,long chargedTokens,String costStatus) {
            this(traceId,requestId,provider,model,status,startedAt,durationMs,reservedTokens,inputTokens,outputTokens,chargedTokens,costStatus,null,null,null);
        }
    }
    public record Summary(String day,String timezone,Limits limits,int active,int globalActive,long requests,
                          long knownTokens,long unknownUsageRequests,long budgetChargedTokens,long remainingTokens,
                          long failures,String costStatus,String scope,LatencyProfile latency) {
        public Summary(String day,String timezone,Limits limits,int active,int globalActive,long requests,
                       long knownTokens,long unknownUsageRequests,long budgetChargedTokens,long remainingTokens,
                       long failures,String costStatus,String scope) {
            this(day,timezone,limits,active,globalActive,requests,knownTokens,unknownUsageRequests,budgetChargedTokens,remainingTokens,failures,costStatus,scope,
                 new LatencyProfile(0,0,0,0,null,null,null,null,null,null));
        }
    }
    public static class Day { public List<Event> events=new ArrayList<>(); }
    public static class Denied extends IllegalStateException { public Denied(String message){super(message);} }
    private static class Circuit { int failures; long until; boolean probe; }
    private record Pending(Lease lease,Long input,Long output,String status,Long ttftMs) {}
    private record UsdReservation(Lease lease,double usd) {}
    private final ObjectMapper json; private final Path root; private final Clock clock; private final Limits limits;
    @Value("${app.coding.admin-daily-tokens:0}") private long adminDailyTokens;
    @Value("${app.governance.daily-usd-cap:0}") private double dailyUsdCap;
    public synchronized void setDailyUsdCap(double cap) {
        if(!Double.isFinite(cap)||cap<0)throw new IllegalArgumentException("Invalid daily USD cap");
        dailyUsdCap=cap;
    }
    /** Frozen pricing-v2-verified-20261127 peak, uncached USD / 1M tokens.
     * Local Qwen has zero incremental API spend; GPU amortization needs elapsed time and is excluded.
     * These estimates are not current provider invoices. Unknown models or usage remain unknown.
     */
    public static Double estimateCostUsd(String model,Long inTok,Long outTok) {
        if(model==null||valid(inTok)==null||valid(outTok)==null)return null;
        double input,output;
        switch(model.toLowerCase(Locale.ROOT)) {
            case "qwen3-4b", "qwen/qwen3-4b" -> {input=0;output=0;}
            case "deepseek-v4.1-flash", "deepseek-v4.1-flash-1017" -> {input=0.30;output=1.20;}
            case "deepseek-v4-pro", "deepseek-v4-pro-0813" -> {input=1.32;output=3.96;}
            default -> {return null;}
        }
        return inTok/1_000_000.0*input+outTok/1_000_000.0*output;
    }
    /** Conservative bound using the same frozen output prices as estimateCostUsd.
     * Unknown models reserve zero USD; this is not a claim that their provider is free.
     */
    public static double estimateConservativeReservationUsd(String model,long reservedTokens) {
        if(reservedTokens<=0)return 0.0;
        Double estimate=estimateCostUsd(model,0L,1_000_000L);
        return estimate==null?0.0:reservedTokens/1_000_000.0*estimate;
    }
    /** Current account only, including pending settlements and requests crossing UTC midnight. */
    public synchronized double inFlightUsdReserved() {
        return inFlightUsdReserved(UserContext.current().id());
    }
    private double inFlightUsdReserved(String owner) {
        return usdReservations.values().stream().filter(r->r.lease().owner().equals(owner))
                .mapToDouble(UsdReservation::usd).sum();
    }
    public synchronized double estimatedUsdSpent() {
        flushPending(); return estimatedUsdSpent(load(UserContext.current().id(),date()));
    }
    private static double estimatedUsdSpent(Day day) {
        return day.events.stream().map(e->estimateCostUsd(e.model(),e.inputTokens(),e.outputTokens()))
                .filter(Objects::nonNull).mapToDouble(Double::doubleValue).sum();
    }
    private final Map<String,Day> days=new HashMap<>(); private final Map<String,Circuit> circuits=new HashMap<>();
    private final Map<String,Pending> pending=new LinkedHashMap<>();
    private final Map<String,Double> routerLatencyByRequest=new LinkedHashMap<>(64,0.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<String,Double> eldest){return size()>512;}
    };
    private final Set<String> active=new HashSet<>(); private final Map<String,Integer> owners=new HashMap<>();
    // Mutated under this instance's monitor together with active, only after durable ledger writes.
    private final Map<String,UsdReservation> usdReservations=new HashMap<>();
    @org.springframework.beans.factory.annotation.Autowired
    public ModelGovernance(ObjectMapper json,@Value("${app.governance.dir:tmp/governance}") String dir,
      @Value("${app.governance.account-concurrency:2}") int account,@Value("${app.governance.global-concurrency:8}") int global,
      @Value("${app.governance.daily-requests:100}") int requests,@Value("${app.governance.daily-tokens:200000}") long tokens,
      @Value("${app.governance.output-tokens:4096}") int output) { this(json,Path.of(dir),Clock.systemUTC(),new Limits(account,global,requests,tokens,output)); }
    public ModelGovernance(ObjectMapper json,Path root,Clock clock,Limits limits) {
        this.json=json;this.root=root.toAbsolutePath().normalize();this.clock=clock;this.limits=limits;
        if(limits.accountConcurrency()<1||limits.globalConcurrency()<1||limits.dailyRequests()<1||limits.dailyRequests()>100000||limits.dailyTokens()<1||limits.outputTokens()<1)throw new IllegalArgumentException("Invalid model governance limits");
        try { if(Files.isSymbolicLink(this.root))throw new IllegalStateException();Files.createDirectories(this.root); }
        catch(Exception e){throw new IllegalStateException("模型用量目录不可用");}
    }
    /** Administrator-managed, tightening-only account policy; no user write API. Re-read before admission. */
    public Limits accountLimits() { return accountLimits(limits.outputTokens()); }
    public int codingOutputLimit(int configured) { return accountLimits(configured).outputTokens(); }
    private Limits accountLimits(int outputCeiling) {
        String owner=UserContext.current().id();
        long daily = "admin".equals(owner) && adminDailyTokens > 0 ? Math.max(limits.dailyTokens(), Math.min(adminDailyTokens, 50000000L)) : limits.dailyTokens();
        Limits base = new Limits(limits.accountConcurrency(),limits.globalConcurrency(),limits.dailyRequests(),daily,limits.outputTokens());
        if(!UserContext.validId(owner))throw new Denied("账号额度配置不可用");
        Path directory=root.resolve(owner),file=directory.resolve("limits.json");
        try {
            if(Files.isSymbolicLink(root)||Files.isSymbolicLink(directory)||Files.isSymbolicLink(file))throw new IllegalStateException();
            java.nio.file.attribute.BasicFileAttributes attributes;
            try{
                var ownerAttributes=Files.readAttributes(directory,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                if(!ownerAttributes.isDirectory())throw new IllegalStateException();
                attributes=Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            }
            catch(NoSuchFileException absent){return new Limits(base.accountConcurrency(),base.globalConcurrency(),base.dailyRequests(),base.dailyTokens(),outputCeiling);}
            if(!attributes.isRegularFile()||attributes.size()>4096)throw new IllegalStateException();
            byte[] policyBytes;try(var stream=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){policyBytes=stream.readNBytes(4097);}
            if(policyBytes.length>4096)throw new IllegalStateException();
            com.fasterxml.jackson.databind.JsonNode policy=json.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(policyBytes);
            if(policy==null||!policy.isObject())throw new IllegalStateException();
            var fields=policy.fieldNames();
            while(fields.hasNext())if(!Set.of("accountConcurrency","dailyRequests","dailyTokens","outputTokens").contains(fields.next()))throw new IllegalStateException();
            return new Limits((int)tightened(policy,"accountConcurrency",base.accountConcurrency()),base.globalConcurrency(),
                (int)tightened(policy,"dailyRequests",base.dailyRequests()),tightened(policy,"dailyTokens",base.dailyTokens()),
                (int)tightened(policy,"outputTokens",outputCeiling));
        }catch(Exception invalid){throw new Denied("账号额度配置不可用，已停止新调用");}
    }
    private static long tightened(com.fasterxml.jackson.databind.JsonNode policy,String name,long ceiling) {
        var value=policy.get(name);if(value==null)return ceiling;
        if(!value.isIntegralNumber()||!value.canConvertToLong()||value.longValue()<1||value.longValue()>ceiling)throw new IllegalArgumentException();
        return value.longValue();
    }
    /** Offline comparison against this account's current headroom. No new lease, usage event or charge. */
    public synchronized void checkOfflineBudget(long requests, long tokens, java.math.BigDecimal usd) {
        Summary current = summary();
        if (requests < 0 || tokens < 0 || usd != null && usd.signum() < 0
                || requests > current.limits().dailyRequests() - current.requests() || tokens > current.remainingTokens())
            throw new Denied("候选组超过当前账号剩余请求或 Token 额度");
        if (!Double.isFinite(dailyUsdCap) || dailyUsdCap < 0 || dailyUsdCap > 0 && (usd == null
                || usd.add(java.math.BigDecimal.valueOf(estimatedUsdSpent())).add(java.math.BigDecimal.valueOf(inFlightUsdReserved()))
                    .compareTo(java.math.BigDecimal.valueOf(dailyUsdCap)) > 0))
            throw new Denied("候选组费用未知或超过当前账号剩余额度");
    }

    public synchronized Lease reserve(String provider,String model,long reservedTokens) {
        flushPending();
        String owner=UserContext.current().id(),day=date();Limits limits=accountLimits();Day ledger=load(owner,day);
        if(!Double.isFinite(dailyUsdCap)||dailyUsdCap<0)throw new Denied("费用上限配置不可用");
        if(reservedTokens<1||reservedTokens>limits.dailyTokens())throw new Denied("单次模型请求超过每日 Token 预算，请缩短上下文");
        double reserveUsd=estimateConservativeReservationUsd(model,reservedTokens);
        if(dailyUsdCap>0&&estimatedUsdSpent(ledger)+inFlightUsdReserved(owner)+reserveUsd>dailyUsdCap)
            throw new Denied("今日估算及在途预扣费用将超出上限，已触发成本熔断");
        if(active.size()>=limits.globalConcurrency()||owners.getOrDefault(owner,0)>=limits.accountConcurrency())throw new Denied("模型请求并发已满，请稍后重试");
        if(ledger.events.size()>=limits.dailyRequests())throw new Denied("今日模型请求次数已用完");
        long charged=ledger.events.stream().mapToLong(Event::chargedTokens).sum();
        if(charged>limits.dailyTokens()-reservedTokens)throw new Denied("今日模型 Token 预算不足；未知用量会保守保留预留额度");
        String safeProvider=label(provider),safeModel=label(model);Circuit circuit=circuits.computeIfAbsent(owner+":"+safeProvider+":"+safeModel,k->new Circuit());
        long now=clock.millis();if(circuit.until>now||circuit.probe)throw new Denied("模型连续失败，熔断等待中，请稍后重试");
        if(circuit.failures>=3)circuit.probe=true;
        String id=UUID.randomUUID().toString();Event e=new Event(id,requestId(),safeProvider,safeModel,"RUNNING",now,0,reservedTokens,null,null,reservedTokens,"UNKNOWN");
        ledger.events.add(e);try{save(owner,day,ledger);}catch(RuntimeException failure){ledger.events.remove(e);circuit.probe=false;throw failure;}
        Lease lease=new Lease(id,owner,day);
        active.add(id);owners.merge(owner,1,Integer::sum);usdReservations.put(id,new UsdReservation(lease,reserveUsd));return lease;
    }
    /** Record content-free 64M router latency correlated to a validated 32-hex gateway requestId. */
    public synchronized void recordRouterLatency(String requestId,double latencyMs) {
        if(requestId==null||!requestId.matches("[a-f0-9]{32}")||!Double.isFinite(latencyMs)||latencyMs<=0||latencyMs>600000)return;
        routerLatencyByRequest.put(requestId,Math.round(latencyMs*10.0)/10.0);
    }
    public synchronized void finish(Lease lease,Long inputTokens,Long outputTokens,String status) {
        finish(lease,inputTokens,outputTokens,status,null);
    }
    public synchronized void finish(Lease lease,Long inputTokens,Long outputTokens,String status,Long ttftMs) {
        if(lease==null||!active.contains(lease.traceId()))return;
        UsdReservation reservation=usdReservations.get(lease.traceId());
        if(reservation==null||!reservation.lease().equals(lease))throw new IllegalArgumentException("Invalid model lease identity");
        if(!Set.of("SUCCEEDED","FAILED","CANCELLED","UNKNOWN").contains(status))throw new IllegalArgumentException("Invalid model completion status");
        Pending deferred=pending.get(lease.traceId());if(deferred!=null){inputTokens=deferred.input();outputTokens=deferred.output();status=deferred.status();ttftMs=deferred.ttftMs();}
        Day ledger=load(lease.owner(),lease.day());
        for(int i=0;i<ledger.events.size();i++) {Event old=ledger.events.get(i);if(!old.traceId().equals(lease.traceId()))continue;
            Long input=valid(inputTokens),output=valid(outputTokens);boolean known=input!=null&&output!=null;
            // A BYOK server can omit or underreport usage; quota never refunds the conservative reservation.
            long charge=known?Math.max(old.reservedTokens(),Math.addExact(input,output)):old.reservedTokens();
            long durationMs=Math.max(0,clock.millis()-old.startedAt());
            Long safeTtft=ttftMs==null||ttftMs<0?null:Math.min(ttftMs,durationMs);
            Double tpotMs=safeTtft!=null&&output!=null&&output>1&&durationMs>=safeTtft
                    ?Math.round(((durationMs-safeTtft)/(double)(output-1))*10.0)/10.0:null;
            Double routerMs=old.requestId()==null?null:routerLatencyByRequest.remove(old.requestId());
            Event done=new Event(old.traceId(),old.requestId(),old.provider(),old.model(),status,old.startedAt(),durationMs,old.reservedTokens(),input,output,charge,"UNKNOWN",safeTtft,tpotMs,routerMs);
            ledger.events.set(i,done);try{save(lease.owner(),lease.day(),ledger);}catch(RuntimeException failure){ledger.events.set(i,old);pending.putIfAbsent(lease.traceId(),new Pending(lease,inputTokens,outputTokens,status,ttftMs));throw failure;}
            pending.remove(lease.traceId());active.remove(lease.traceId());usdReservations.remove(lease.traceId());owners.compute(lease.owner(),(k,v)->v==null||v<=1?null:v-1);
            Circuit c=circuits.computeIfAbsent(lease.owner()+":"+old.provider()+":"+old.model(),k->new Circuit());c.probe=false;
            if(status.equals("SUCCEEDED")){c.failures=0;c.until=0;}else if(status.equals("FAILED")||status.equals("UNKNOWN")){if(++c.failures>=3)c.until=clock.millis()+30000;}
            var prefix = inFlightPrefixes.remove(lease.traceId());
            if(traceStore!=null)try{
                var trace = traceStore.completeTrace(lease.owner(),done,"model_call",null,null);
                if (inferenceSla != null) inferenceSla.record(trace, prefix);
            }catch(RuntimeException ignored){/* Optional replay must not change settled model accounting. */}
            return;
        }
    }
    private void flushPending(){for(Pending item:List.copyOf(pending.values()))finish(item.lease(),item.input(),item.output(),item.status(),item.ttftMs());}
    public synchronized Summary summary() {
        flushPending();
        String owner=UserContext.current().id();Limits limits=accountLimits();Day d=load(owner,date());long known=0,unknown=0,charged=0,failed=0;
        var durations=new ArrayList<Long>();var ttfts=new ArrayList<Long>();double tpotSum=0,routerSum=0;int tpotN=0,routerN=0;
        for(Event e:d.events){
            charged+=e.chargedTokens();if(e.inputTokens()!=null&&e.outputTokens()!=null)known+=e.inputTokens()+e.outputTokens();else unknown++;
            if(Set.of("FAILED","UNKNOWN","CANCELLED").contains(e.status()))failed++;
            if(!"RUNNING".equals(e.status())&&e.durationMs()>=0)durations.add(e.durationMs());
            if(e.ttftMs()!=null&&e.ttftMs()>=0)ttfts.add(e.ttftMs());
            if(e.tpotMs()!=null&&Double.isFinite(e.tpotMs())&&e.tpotMs()>=0){tpotSum+=e.tpotMs();tpotN++;}
            if(e.routerLatencyMs()!=null&&Double.isFinite(e.routerLatencyMs())&&e.routerLatencyMs()>=0){routerSum+=e.routerLatencyMs();routerN++;}
        }
        LatencyProfile profile=new LatencyProfile(
                durations.size(),ttfts.size(),tpotN,routerN,
                percentileLong(durations,0.50),percentileLong(durations,0.95),
                percentileLong(ttfts,0.50),percentileLong(ttfts,0.95),
                tpotN>0?Math.round((tpotSum/tpotN)*10.0)/10.0:null,
                routerN>0?Math.round((routerSum/routerN)*10.0)/10.0:null);
        return new Summary(date(),"UTC",limits,owners.getOrDefault(owner,0),UserContext.current().admin()?active.size():-1,d.events.size(),known,unknown,charged,Math.max(0,limits.dailyTokens()-charged),failed,"UNKNOWN","当前服务实例受控模型调用；预算扣除至少为预留估算，与实际已知Token分别统计；不含外部嵌入/PPT服务，费用未配置价格",profile);
    }
    private static Long percentileLong(List<Long> values,double q) {
        if(values.isEmpty())return null;
        var sorted=new ArrayList<>(values);Collections.sort(sorted);
        double pos=(sorted.size()-1)*q;int lo=(int)Math.floor(pos),hi=(int)Math.ceil(pos);
        return Math.round(sorted.get(lo)+(sorted.get(hi)-sorted.get(lo))*(pos-lo));
    }
    public synchronized List<Event> events(){flushPending();var items=new ArrayList<>(load(UserContext.current().id(),date()).events);Collections.reverse(items);return items.stream().limit(100).toList();}
    /** Offline diagnostics must neither settle pending calls nor turn persisted RUNNING entries into UNKNOWN.
     * This snapshot does not populate caches, create directories or write recovery state. */
    public synchronized List<Event> readOnlyRecentEventsCurrent() {
        String owner=UserContext.current().id(),day=date();
        if(!UserContext.validId(owner))throw new IllegalStateException("Ledger snapshot unavailable");
        Day snapshot=days.get(owner+":"+day);
        if(snapshot==null) {
            Path file=file(owner,day);
            try {
                Path part=file.getRoot();
                for(Path component:file) {
                    part=part.resolve(component);
                    if(Files.isSymbolicLink(part))throw new IllegalStateException();
                    if(Files.exists(part,LinkOption.NOFOLLOW_LINKS)&&Files.readAttributes(part,
                            java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS).isOther())throw new IllegalStateException();
                }
                if(!Files.exists(file,LinkOption.NOFOLLOW_LINKS))return List.of();
                if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)||Files.size(file)>16*1024*1024)throw new IllegalStateException();
                try(var input=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
                    byte[] bytes=input.readNBytes(16*1024*1024+1);
                    if(bytes.length>16*1024*1024)throw new IllegalStateException();
                    snapshot=json.readerFor(Day.class).with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readValue(bytes);
                }
            }catch(Exception failure){throw new IllegalStateException("Ledger snapshot unavailable");}
        }
        if(snapshot==null||snapshot.events==null||snapshot.events.size()>100000)throw new IllegalStateException("Ledger snapshot unavailable");
        var items=new ArrayList<>(snapshot.events);Collections.reverse(items);return items.stream().limit(100).toList();
    }
    private static String requestId(){String value=org.slf4j.MDC.get("requestId");return value!=null&&value.matches("[a-f0-9]{32}")?value:null;}
    private String date(){return LocalDate.now(clock).toString();}
    private static Long valid(Long n){return n==null||n<0||n>1000000000000L?null:n;}
    private static String label(String value){return value!=null&&value.matches("[a-zA-Z0-9._:/-]{1,120}")&&!value.contains("://")?value:"custom";}
    private Day load(String owner,String day){
        if(!UserContext.validId(owner)||!day.matches("\\d{4}-\\d{2}-\\d{2}"))throw new IllegalArgumentException("Invalid ledger identity");
        String key=owner+":"+day;if(days.containsKey(key))return days.get(key);
        Path file=file(owner,day);try { if(Files.isSymbolicLink(file.getParent())||Files.isSymbolicLink(file))throw new IllegalStateException();Day d=Files.exists(file)?json.readValue(file.toFile(),Day.class):new Day();
            boolean changed=false;for(int i=0;i<d.events.size();i++){Event e=d.events.get(i);if(e.status().equals("RUNNING")){d.events.set(i,new Event(e.traceId(),e.requestId(),e.provider(),e.model(),"UNKNOWN",e.startedAt(),0,e.reservedTokens(),null,null,e.reservedTokens(),"UNKNOWN"));changed=true;}}
            if(changed)save(owner,day,d);days.put(key,d);return d;
        }catch(Exception e){throw new IllegalStateException("模型用量账本不可读取，请恢复账本后重试");}
    }
    private Path file(String owner,String day){return root.resolve(owner).resolve(day+".json");}
    private void save(String owner,String day,Day d){Path f=file(owner,day),temp=null;try{if(Files.isSymbolicLink(f.getParent())||Files.isSymbolicLink(f))throw new IllegalStateException();Files.createDirectories(f.getParent());temp=Files.createTempFile(f.getParent(),".usage-",".tmp");json.writeValue(temp.toFile(),d);try{Files.move(temp,f,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}catch(AtomicMoveNotSupportedException e){Files.move(temp,f,StandardCopyOption.REPLACE_EXISTING);}}catch(Exception e){throw new IllegalStateException("模型用量账本不可写入，已停止新调用");}finally{if(temp!=null)try{Files.deleteIfExists(temp);}catch(Exception ignored){}}}

    public ChatModel govern(ChatModel delegate,String provider,String model){return new ChatModel(){
        public ChatOptions getDefaultOptions(){return delegate.getDefaultOptions();}
        public ChatResponse call(Prompt prompt){return controlled(delegate,limited(prompt,delegate.getDefaultOptions()),provider,model);}
        public Flux<ChatResponse> stream(Prompt prompt){UserContext.User captured=currentOrNull();String capturedRequest=requestId();return Flux.deferContextual(context->{
            UserContext.User owner=context.getOrDefault(UserContext.User.class,captured);if(owner==null)return Flux.error(new IllegalStateException("Missing authenticated user context"));
            String candidate=context.getOrDefault("requestId",capturedRequest);String request=candidate!=null&&candidate.matches("[a-f0-9]{32}")?candidate:null;
            return UserContext.call(owner,()->{
            Prompt limited=limited(prompt,delegate.getDefaultOptions());
            // Tool loops need synchronous tool execution between governed model calls. They return a final event, not token chunks.
            if(internalTools(limited)){String previous=org.slf4j.MDC.get("requestId");try{setRequestId(request);return Flux.just(new com.yangbin.yangbinaiagent.models.ModelStreaming.CompletedResponse(controlled(delegate,limited,provider,model)));}finally{setRequestId(previous);}}
            Lease lease;long streamStartedAt=clock.millis();String previous=org.slf4j.MDC.get("requestId");try{setRequestId(request);lease=reserve(provider,model,reservation(limited));}finally{setRequestId(previous);}AtomicReference<Long[]> tokens=new AtomicReference<>(new Long[]{null,null});AtomicReference<Long> firstTokenMs=new AtomicReference<>();AtomicBoolean done=new AtomicBoolean();
            observePrefix(lease, model, limited);
            Flux<ChatResponse> source;try{source=com.yangbin.yangbinaiagent.models.ModelStreaming.stream(delegate,limited);}catch(RuntimeException e){finish(lease,null,null,"FAILED",null);throw safeModelFailure();}
            return source.doOnNext(response->{
                if(firstTokenMs.get()==null&&hasVisibleChunk(response))firstTokenMs.compareAndSet(null,Math.max(0L,clock.millis()-streamStartedAt));
                Long[] next=usage(response);if(next[0]!=null&&next[1]!=null)tokens.set(next);
            })
             .doOnComplete(()->{if(done.compareAndSet(false,true)){Long[] u=tokens.get();finish(lease,u[0],u[1],"SUCCEEDED",firstTokenMs.get());}})
             .doOnError(e->{if(done.compareAndSet(false,true))finish(lease,null,null,"FAILED",firstTokenMs.get());})
             .doFinally(signal->{if(done.compareAndSet(false,true))finish(lease,null,null,"CANCELLED",firstTokenMs.get());})
             .onErrorMap(error->safeModelFailure());
        });});}
    };}
    private static UserContext.User currentOrNull(){try{return UserContext.current();}catch(IllegalStateException missing){return null;}}
    private static IllegalStateException safeModelFailure(){return new IllegalStateException("模型调用未完成或账本未能保存，请查看调用状态；不会自动重试");}
    private static void setRequestId(String id){if(id==null)org.slf4j.MDC.remove("requestId");else org.slf4j.MDC.put("requestId",id);}
    private ChatResponse once(ChatModel delegate,Prompt prompt,String provider,String model){Lease lease=reserve(provider,model,reservation(prompt));observePrefix(lease, model, prompt);try{ChatResponse response=delegate.call(prompt);Long[] usage=usage(response);finish(lease,usage[0],usage[1],"SUCCEEDED");return response;}catch(RuntimeException e){finish(lease,null,null,"FAILED");throw safeModelFailure();}}
    private static boolean internalTools(Prompt prompt){if(!(prompt.getOptions() instanceof ToolCallingChatOptions t))return false;return !Boolean.FALSE.equals(t.getInternalToolExecutionEnabled())&&((t.getToolCallbacks()!=null&&!t.getToolCallbacks().isEmpty())||(t.getToolNames()!=null&&!t.getToolNames().isEmpty()));}
    private ChatResponse controlled(ChatModel delegate,Prompt prompt,String provider,String model){
        if(!internalTools(prompt))return once(delegate,prompt,provider,model);
        ToolCallingChatOptions options=prompt.getOptions().copy();options.setInternalToolExecutionEnabled(false);
        var manager=org.springframework.ai.model.tool.ToolCallingManager.builder().build();Prompt turn=new Prompt(prompt.getInstructions(),options);
        for(int step=0;step<20;step++){
            if(Thread.currentThread().isInterrupted())throw new Denied("模型工具任务已取消");
            ChatResponse response=once(delegate,turn,provider,model);if(!response.hasToolCalls())return response;
            var result=manager.executeToolCalls(turn,response);if(result.returnDirect())return new ChatResponse(org.springframework.ai.model.tool.ToolExecutionResult.buildGenerations(result),response.getMetadata());
            turn=new Prompt(result.conversationHistory(),options);
        }
        throw new Denied("模型工具任务达到20轮上限，请缩小任务后继续");
    }
    private static <T>T choose(T preferred,T fallback){return preferred==null?fallback:preferred;}
    private Prompt limited(Prompt prompt,ChatOptions defaults){Limits limits=accountLimits();ChatOptions options=prompt.getOptions()!=null?prompt.getOptions():defaults;
        Integer requested=options==null?null:options.getMaxTokens();if(requested==null&&defaults!=null)requested=defaults.getMaxTokens();
        var b=ToolCallingChatOptions.builder().maxTokens(requested==null?limits.outputTokens():Math.min(limits.outputTokens(),Math.max(1,requested)));
        if(options!=null){b.model(choose(options.getModel(),defaults==null?null:defaults.getModel())).temperature(choose(options.getTemperature(),defaults==null?null:defaults.getTemperature())).topP(choose(options.getTopP(),defaults==null?null:defaults.getTopP())).topK(choose(options.getTopK(),defaults==null?null:defaults.getTopK())).frequencyPenalty(choose(options.getFrequencyPenalty(),defaults==null?null:defaults.getFrequencyPenalty())).presencePenalty(choose(options.getPresencePenalty(),defaults==null?null:defaults.getPresencePenalty())).stopSequences(choose(options.getStopSequences(),defaults==null?null:defaults.getStopSequences()));}
        ToolCallingChatOptions tools=options instanceof ToolCallingChatOptions t?t:defaults instanceof ToolCallingChatOptions t?t:null;
        if (tools != null) {
            if (tools.getToolCallbacks() != null) b.toolCallbacks(tools.getToolCallbacks().stream()
                    .sorted(Comparator.comparing(callback -> callback.getToolDefinition().name())).toList());
            if (tools.getToolNames() != null) b.toolNames(new TreeSet<>(tools.getToolNames()));
            if (tools.getToolContext() != null) b.toolContext(tools.getToolContext());
            b.internalToolExecutionEnabled(tools.getInternalToolExecutionEnabled());
        }
        return new Prompt(prompt.getInstructions(),b.build());}
    private long reservation(Prompt prompt){long input=1024;for(var m:prompt.getInstructions()){input+=Objects.toString(m.getText(),"").getBytes(StandardCharsets.UTF_8).length+128;
            if(m instanceof org.springframework.ai.chat.messages.AssistantMessage a)for(var call:a.getToolCalls())input+=Objects.toString(call.arguments(),"").getBytes(StandardCharsets.UTF_8).length+128;
            if(m instanceof org.springframework.ai.chat.messages.ToolResponseMessage t)for(var response:t.getResponses())input+=Objects.toString(response.responseData(),"").getBytes(StandardCharsets.UTF_8).length+128;
        }
        if(prompt.getOptions() instanceof ToolCallingChatOptions t&&t.getToolCallbacks()!=null)for(var tool:t.getToolCallbacks())input+=tool.getToolDefinition().inputSchema().getBytes(StandardCharsets.UTF_8).length+512;
        return input+prompt.getOptions().getMaxTokens();}
    private static boolean hasVisibleChunk(ChatResponse r){if(r==null||r.getResults()==null)return false;for(var g:r.getResults()){if(g==null||g.getOutput()==null)continue;String t=g.getOutput().getText();if(t!=null&&!t.isEmpty())return true;if(g.getOutput().hasToolCalls())return true;}return false;}
    private static Long[] usage(ChatResponse r){if(r==null||r.getMetadata()==null)return new Long[]{null,null};Usage u=r.getMetadata().getUsage();if(u==null||u instanceof EmptyUsage)return new Long[]{null,null};return new Long[]{u.getPromptTokens()==null?null:u.getPromptTokens().longValue(),u.getCompletionTokens()==null?null:u.getCompletionTokens().longValue()};}
}
