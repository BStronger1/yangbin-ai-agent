package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.mcp.ExternalMcpRegistry;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded asynchronous JSONL bridge. Tool arguments carry no account or transport authority. */
final class ExternalMcpRequests implements AutoCloseable {
    private static final Set<String> FORBIDDEN=Set.of("ownerid","accountid","authorization","proxyauthorization","url","endpoint","endpointurl",
        "bearertoken","apikey","token","accesstoken","refreshtoken","secret","clientsecret","credential","credentials","password","headers","cookie","proto","constructor","prototype");
    private final ObjectMapper json;
    private final CodingRuntime.ExternalMcpCallHandler handler;
    private final BufferedWriter writer;
    private final ScheduledExecutorService timer;
    private final ExecutorService tasks=new ThreadPoolExecutor(0,4,30,TimeUnit.SECONDS,new SynchronousQueue<>(),Thread.ofVirtual().name("coding-external-mcp-",0).factory());
    private final ExecutorService responses=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8),Thread.ofVirtual().name("coding-external-mcp-response-",0).factory());
    private final ConcurrentMap<String,Call> pending=new ConcurrentHashMap<>();
    private final Set<String> seen=ConcurrentHashMap.newKeySet();
    private volatile boolean closed;
    private final class Call {
        final String id;final AtomicBoolean done=new AtomicBoolean();volatile Future<?> task,deadline;
        Call(String id){this.id=id;}
        void finish(Map<String,Object> response){if(!done.compareAndSet(false,true))return;pending.remove(id,this);if(deadline!=null)deadline.cancel(false);if(!closed)send(id,response);}
        void cancel(){done.set(true);pending.remove(id,this);if(deadline!=null)deadline.cancel(false);if(task!=null)task.cancel(true);}
    }
    ExternalMcpRequests(ObjectMapper json,CodingRuntime.ExternalMcpCallHandler handler,BufferedWriter writer,ScheduledExecutorService timer){this.json=json;this.handler=handler;this.writer=writer;this.timer=timer;}
    void submit(Map<String,Object> item){
        String id=Objects.toString(item.get("requestId"),"");
        if(closed||!id.matches("[A-Za-z0-9_-]{1,80}"))return;
        // Never replay a request ID, including after a timeout where remote effects may be unknown.
        if(seen.contains(id))return;
        if(seen.size()>=256){send(id,failure("NO_EFFECT","外部 MCP 请求超过任务上限"));return;}
        if(!seen.add(id))return;
        if(handler==null){send(id,failure("NO_EFFECT","当前宿主不支持外部 MCP 调用"));return;}
        final String serverId,toolName;final Map<String,Object> arguments;
        try{
            if(!(item.get("serverId") instanceof String server)||!server.matches("(?i)[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))throw new IllegalArgumentException();
            if(!(item.get("toolName") instanceof String tool)||!tool.matches("[A-Za-z0-9_][A-Za-z0-9_.:/-]{0,127}"))throw new IllegalArgumentException();
            serverId=server.toLowerCase(Locale.ROOT);toolName=tool;
            arguments=normalizeArguments(json,item.getOrDefault("arguments",Map.of()));
        }catch(Exception invalid){send(id,failure("NO_EFFECT","外部 MCP 调用参数无效"));return;}
        Call call=new Call(id);pending.put(id,call);
        try{
            call.deadline=timer.schedule(()->{call.finish(failure("UNKNOWN_EFFECT","外部 MCP 调用超时；远端结果未知，不会自动重试"));if(call.task!=null)call.task.cancel(true);},30,TimeUnit.SECONDS);
            call.task=tasks.submit(()->{
                try{
                    if(call.done.get())return;
                    Map<String,Object> value=handler.call(serverId,toolName,arguments);
                    if(!Boolean.TRUE.equals(value.get("success"))){call.finish(failure("UNKNOWN_EFFECT","外部 MCP 工具报告失败；请核查远端结果"));return;}
                    var result=new LinkedHashMap<String,Object>();result.put("ok",true);result.put("serverId",serverId);result.put("toolName",toolName);
                    String text=Objects.toString(value.get("result"),"");int end=Math.min(text.length(),12000);
                    if(end>0&&end<text.length()&&Character.isHighSurrogate(text.charAt(end-1)))end--;
                    result.put("result",text.substring(0,end));result.put("truncated",Boolean.TRUE.equals(value.get("truncated"))||end<text.length());
                    result.put("durationMs",value.get("durationMs") instanceof Number n?Math.max(0,Math.min(30000,n.longValue())):0L);
                    call.finish(result);
                }catch(ExternalMcpRegistry.CodingCallException failure){call.finish(failure(failure.effect(),failure.getMessage()));}
                catch(Exception ignored){call.finish(failure("UNKNOWN_EFFECT","外部 MCP 调用暂不可用；远端结果未知，不会自动重试"));}
            });
            if(call.done.get())call.task.cancel(true);
        }catch(RejectedExecutionException busy){call.finish(failure("NO_EFFECT","外部 MCP 调用繁忙，请稍后重试"));}
    }
    static Map<String,Object> normalizeArguments(ObjectMapper json,Object source)throws IOException {
        if(!(source instanceof Map<?,?>))throw new IllegalArgumentException("外部 MCP 参数必须为 JSON 对象");
        if(json.writeValueAsBytes(source).length>32768)throw new IllegalArgumentException("外部 MCP 参数过大");
        @SuppressWarnings("unchecked") Map<String,Object> clean=(Map<String,Object>)clean(source,0,new int[]{0});return clean;
    }
    private static Object clean(Object source,int depth,int[] count){
        if(depth>12||++count[0]>4096)throw new IllegalArgumentException("外部 MCP 参数超出结构限制");
        if(source instanceof Map<?,?> map){var result=new LinkedHashMap<String,Object>();map.forEach((key,value)->{
            if(!(key instanceof String text))throw new IllegalArgumentException();
            if(!FORBIDDEN.contains(text.toLowerCase(Locale.ROOT).replaceAll("[-_]","")))result.put(text,clean(value,depth+1,count));
        });return result;}
        if(source instanceof List<?> list){var result=new ArrayList<>();for(Object value:list)result.add(clean(value,depth+1,count));return result;}
        if(source==null||source instanceof String||source instanceof Boolean)return source;
        if(source instanceof Number number&&Double.isFinite(number.doubleValue()))return source;
        throw new IllegalArgumentException("外部 MCP 参数必须为 JSON");
    }
    private static Map<String,Object> failure(String effect,String message){return Map.of("ok",false,"effect",effect,"error",message);}
    void cancel(String id){Call call=pending.get(id);if(call!=null)call.cancel();}
    private void send(String id,Map<String,Object> payload){
        var response=new LinkedHashMap<String,Object>(payload);response.put("type","external_mcp_result");response.put("requestId",id);
        try{responses.execute(()->{try{synchronized(writer){if(!closed){writer.write(json.writeValueAsString(response));writer.newLine();writer.flush();}}}catch(IOException ignored){}});}catch(RejectedExecutionException ignored){/* Node has its own bounded deadline. */}
    }
    @Override public void close(){closed=true;pending.values().forEach(Call::cancel);pending.clear();tasks.shutdownNow();responses.shutdownNow();}
}
