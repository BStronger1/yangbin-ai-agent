package com.yangbin.yangbinaiagent.coding;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;

/** CPU-only arm-blind advisory scorer; no workspace I/O, external calls or learned weights.
 * Bracket balance is a lexical heuristic over partial diff lines, not a syntax parser.
 * Keep extraction, scores and Chinese explanations aligned with patch-verifier.mjs.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PatchVerifierScore(String verifierVersion, int score, String tier, boolean recommended,
        List<String> signals, List<String> warnings, Map<String,Number> features) {
    public static final String VERSION="exec-verifier-v1";
    private static final Pattern GIT=Pattern.compile("^diff --git a/(.*?) b/(.*)$");
    private static final Pattern HUNK=Pattern.compile("^@@ -\\d+(?:,(\\d+))? \\+\\d+(?:,(\\d+))? @@");
    private static final Pattern TEST_FILE=Pattern.compile("(^|/)(tests?|__tests__)(/|_|\\.)|(^|/)[^/]*(?:[._-](?:test|spec)\\.[^/]+|Test\\.java)$",Pattern.CASE_INSENSITIVE);
    private record Diff(Set<String> files,List<String> additions,List<String> removals,int hunks) {}
    private record Inspected(Map<String,?> candidate,String hash,Set<String> files,Map<String,Number> features) {}

    public static PatchVerifierScore evaluate(Map<String,?> candidate) { return evaluate(candidate,List.of()); }
    /** peers may include the candidate itself (matched by identity or ID once). */
    public static PatchVerifierScore evaluate(Map<String,?> candidate,List<? extends Map<String,?>> peers) {
        Inspected current=inspect(candidate);var others=new ArrayList<Inspected>();boolean excluded=false;
        if(peers!=null)for(var peer:peers){
            if(!excluded&&(peer==candidate || !text(current.candidate.get("id")).isEmpty()&&Objects.equals(current.candidate.get("id"),map(peer).get("id")))){excluded=true;continue;}
            others.add(inspect(peer));
        }
        return scored(current,others);
    }
    public static Map<String,Number> extractPatchFeatures(Map<String,?> candidate) { return Collections.unmodifiableMap(inspect(candidate).features); }
    /** New maps, stable score / SHA-256 / ID order; does not modify candidates or files. */
    public static List<Map<String,Object>> rankCandidates(List<? extends Map<String,?>> candidates) {
        if(candidates==null)return List.of();
        var all=candidates.stream().map(PatchVerifierScore::inspect).toList();
        record Ranked(Inspected item,PatchVerifierScore score) {}
        var ranked=new ArrayList<Ranked>();
        for(int i=0;i<all.size();i++){var others=new ArrayList<>(all);others.remove(i);ranked.add(new Ranked(all.get(i),scored(all.get(i),others)));}
        ranked.sort(Comparator.comparingInt((Ranked r)->r.score.score).reversed().thenComparing(r->r.item.hash).thenComparing(r->text(r.item.candidate.get("id"))).thenComparing(r->featureKey(r.score.features)));
        var result=new ArrayList<Map<String,Object>>();
        for(var r:ranked){var row=new LinkedHashMap<String,Object>(r.item.candidate);row.put("verifierScore",r.score);result.add(row);}
        return List.copyOf(result);
    }
    private static String path(String value) {
        String p=value.split("\\t",2)[0].trim().replaceAll("^\"|\"$","").split("\\s+\\d{4}-\\d\\d-\\d\\d",2)[0];
        return p.startsWith("a/")||p.startsWith("b/")?p.substring(2):p;
    }
    private static Diff parseDiff(String diff) {
        var files=new LinkedHashSet<String>();var additions=new ArrayList<String>();var removals=new ArrayList<String>();
        String old="";int hunks=0;boolean inHunk=false;long remainingOld=0,remainingNew=0;
        for(String line:diff.split("\\r\\n|\\n|\\r",-1)){
            if(line.startsWith("diff --git ")){var m=GIT.matcher(line);if(m.find())files.add(path("b/"+m.group(2)));inHunk=false;}
            else if(!inHunk&&line.startsWith("--- "))old=path(line.substring(4));
            else if(!inHunk&&line.startsWith("+++ ")){String next=path(line.substring(4)),file=next.equals("/dev/null")?old:next;if(!file.isEmpty()&&!file.equals("/dev/null"))files.add(file);}
            else if(line.startsWith("@@")){var m=HUNK.matcher(line);if(m.find()){hunks++;inHunk=true;remainingOld=range(m.group(1));remainingNew=range(m.group(2));}else inHunk=false;}
            else if(inHunk&&line.startsWith("+")){additions.add(line.substring(1));remainingNew--;}
            else if(inHunk&&line.startsWith("-")){removals.add(line.substring(1));remainingOld--;}
            else if(inHunk&&line.startsWith(" ")){remainingOld--;remainingNew--;}
            if(inHunk&&remainingOld<=0&&remainingNew<=0)inHunk=false;
        }
        return new Diff(files,additions,removals,hunks);
    }
    private static long range(String s){if(s==null)return 1;try{return Long.parseLong(s);}catch(NumberFormatException ignored){return Long.MAX_VALUE;}}
    private static boolean balanced(List<String> lines){
        String source=String.join("\n",lines);var stack=new ArrayDeque<Character>();char quote=0;boolean block=false,comment=false,escaped=false;
        for(int i=0;i<source.length();i++){
            char c=source.charAt(i),next=i+1<source.length()?source.charAt(i+1):0;
            if(comment){if(c=='\n')comment=false;continue;}
            if(block){if(c=='*'&&next=='/'){block=false;i++;}continue;}
            if(quote!=0){if(escaped)escaped=false;else if(c=='\\')escaped=true;else if(c==quote)quote=0;continue;}
            if(c=='#'||c=='/'&&next=='/'){comment=true;continue;}
            if(c=='/'&&next=='*'){block=true;i++;continue;}
            if(c=='"'||c=='\''||c=='`'){quote=c;continue;}
            if(c=='('||c=='['||c=='{')stack.push(c);
            else if(")]}".indexOf(c)>=0){char wanted=c==')'?'(':c==']'?'[':'{';if(stack.isEmpty()||stack.pop()!=wanted)return false;}
        }
        return stack.isEmpty()&&quote==0&&!block;
    }
    private static Inspected inspect(Map<String,?> candidate){
        Map<String,?> c=candidate==null?Map.of():candidate;String diff=text(first(c,"diff","patchDiff","patch_diff"));Diff d=parseDiff(diff);
        var v=map(first(c,"verification","repairVerification"));var obligations=list(first(v,"obligations","targets"));
        var checks=obligations.isEmpty()?List.of(v):obligations.stream().map(PatchVerifierScore::map).toList();
        int testsRun=sum(checks,"testsRun"),failures=Math.max(sum(checks,"failures"),count(v.get("failures"))),errors=Math.max(sum(checks,"errors"),count(v.get("errors"))),assertionFailures=Math.max(sum(checks,"assertionFailures"),count(v.get("assertionFailures"))),executionFailures=Math.max(sum(checks,"executionFailures"),count(v.get("executionFailures")));
        boolean failedStatus=failed(v.get("status"))||checks.stream().anyMatch(i->failed(i.get("status")));
        boolean testFailed=failedStatus||failures+errors+assertionFailures+executionFailures>0;
        boolean testPassed=!testFailed&&testsRun>0&&upper(v.get("status")).equals("PASSED")&&checks.stream().allMatch(i->upper(i.get("status")).equals("PASSED"));
        var receipts=new ArrayList<Map<String,?>>(list(c.get("receipts")).stream().map(PatchVerifierScore::map).toList());
        for(String key:List.of("receipt","mutationReceipt"))if(c.get(key)!=null)receipts.add(map(c.get(key)));
        var effects=receipts.stream().map(r->upper(first(r,"effect","status"))).toList();
        var summary=map(c.get("visualSelfHeal"));Object visualValue=first(c,"visualCheck","ui_visual_check");if(visualValue==null)visualValue=first(summary,"after","before");var visual=map(visualValue);
        int issues=Math.max(count(visual.get("issueCount")),count(visual.get("overflowCount"))+count(visual.get("consoleErrorCount"))+count(visual.get("brokenImageCount")));
        boolean visualPresent=visual.get("passed") instanceof Boolean||visual.containsKey("issueCount");
        var t=map(first(c,"telemetry","exec_telemetry"));int testFiles=(int)d.files.stream().filter(p->TEST_FILE.matcher(p).find()).count();
        boolean nonempty=!diff.isBlank();int bytes=diff.getBytes(StandardCharsets.UTF_8).length;var f=new LinkedHashMap<String,Number>();
        put(f,"nonempty",nonempty);f.put("patchBytes",bytes);f.put("fileCount",d.files.size());f.put("addedLines",d.additions.size());f.put("deletedLines",d.removals.size());f.put("hunkCount",d.hunks);
        f.put("testFileCount",testFiles);put(f,"touchesTests",testFiles>0);put(f,"oversized",bytes>262144||d.files.size()>20||d.additions.size()+d.removals.size()>2000);
        put(f,"allDeletion",!d.removals.isEmpty()&&d.additions.isEmpty());put(f,"lexicalBalanceOk",balanced(d.additions)&&balanced(d.removals));f.put("lexicalHeuristic",1);
        put(f,"validUnifiedDiff",!d.files.isEmpty()&&d.hunks>0&&! (d.additions.isEmpty()&&d.removals.isEmpty()));
        put(f,"testEvidencePresent",!v.isEmpty());f.put("testsRun",testsRun);f.put("failures",failures);f.put("errors",errors);f.put("assertionFailures",assertionFailures);f.put("executionFailures",executionFailures);
        put(f,"testsPassed",testPassed);put(f,"testsFailed",testFailed);
        f.put("committedReceipts",effects.stream().filter(e->e.equals("COMMITTED")).count());f.put("noEffectReceipts",effects.stream().filter(e->e.equals("NO_EFFECT")).count());
        f.put("unknownReceipts",effects.stream().filter(e->!Set.of("COMMITTED","NO_EFFECT").contains(e)).count());
        put(f,"visualPresent",visualPresent);put(f,"visualPassed",visualPresent&&!Boolean.TRUE.equals(visual.get("stale"))&&Boolean.TRUE.equals(visual.get("passed"))&&issues==0);f.put("visualIssueCount",issues);put(f,"visualStale",Boolean.TRUE.equals(visual.get("stale")));
        f.put("requestCount",count(first(t,"requestCount","actual_requests")));f.put("denialCount",count(first(t,"denialCount","denial_count")));
        f.put("exceptionCount",count(first(t,"exceptionCount","executionFailures")));f.put("unknownRequests",count(first(t,"unknownRequests","unknown_requests")));
        put(f,"abnormalStatus",Set.of("FAILED","ERROR","CANCELLED","INTERRUPTED","UNKNOWN","PARTIAL").contains(upper(c.get("status"))));
        put(f,"snapshotUnavailable",Boolean.TRUE.equals(c.get("snapshotUnavailable")));
        put(f,"recoveryRequired",Boolean.TRUE.equals(c.get("recoveryRequired")));
        f.put("peerCount",0);f.put("fileJaccardMean",0);f.put("identicalPatchVotes",nonempty?1:0);
        return new Inspected(c,hash(diff),d.files,f);
    }
    private static PatchVerifierScore scored(Inspected current,List<Inspected> others){
        var f=new LinkedHashMap<>(current.features);var js=new ArrayList<Double>();
        for(var other:others){var union=new HashSet<>(current.files);union.addAll(other.files);long intersection=current.files.stream().filter(other.files::contains).count();js.add(union.isEmpty()?0.0:(double)intersection/union.size());}
        js.sort(Double::compare);double total=0;for(double j:js)total+=j;
        f.put("peerCount",others.size());double mean=js.isEmpty()?0.0:Math.round(total/js.size()*1e6)/1e6;
        if(mean==Math.rint(mean))f.put("fileJaccardMean",(int)mean);else f.put("fileJaccardMean",mean);
        f.put("identicalPatchVotes",n(f,"nonempty")>0?1+others.stream().filter(o->o.hash.equals(current.hash)).count():0);
        var state=new ScoreState();
        if(yes(f,"nonempty"))state.add(20,"补丁非空");else{state.add(-20,"空补丁");state.cap=15;state.warn("补丁为空，不推荐采用。");}
        if(yes(f,"validUnifiedDiff"))state.add(10,"有效 Unified Diff 修改");else if(yes(f,"nonempty")){state.add(-20,"未识别有效修改");state.cap(35);state.warn("未识别到有效 Unified Diff 修改，请核对候选快照。");}
        if(yes(f,"touchesTests"))state.add(5,"包含测试文件修改");
        if(yes(f,"testsPassed"))state.add(20,"目标测试通过（"+n(f,"testsRun")+" 项）");
        else if(yes(f,"testsFailed")){state.add(-45,"目标测试失败");state.cap(35);state.warn("目标测试失败或不稳定，不推荐采用；请修复断言或执行异常。");}
        else{state.add(-5,"缺少当前候选通过的测试证据");state.warn("未取得当前候选的有效通过测试，评分不代表功能正确。");}
        if(yes(f,"committedReceipts"))state.add(10,"写入回执 COMMITTED");
        if(yes(f,"noEffectReceipts")){state.add(-10,"存在 NO_EFFECT 回执");state.warn("存在 NO_EFFECT 回执，部分操作未产生改动。");}
        if(yes(f,"unknownReceipts")){state.add(-40,"存在 UNKNOWN 写入回执");state.cap(30);state.warn("存在 UNKNOWN 写入回执，需人工核对工作区；不得自动重放写入。");}
        if(yes(f,"visualPassed"))state.add(5,"视觉检查通过");
        else if(yes(f,"visualStale")){state.add(-5,"视觉证据已过期");state.warn("视觉证据早于最终快照或仅有 before 检查，请在最终改动后重新检查。");}
        else if(yes(f,"visualPresent")){state.add(-30,"视觉检查失败");state.cap(40);state.warn("视觉检查失败（"+n(f,"visualIssueCount")+" 项问题），请检查页面。");}
        if(yes(f,"oversized")){state.add(-10,"补丁规模过大");state.warn("补丁规模过大，建议拆分后逐项验证。");}
        if(yes(f,"allDeletion")){state.add(-20,"补丁仅包含删除");state.warn("补丁仅包含删除行，存在功能移除风险。");}
        if(!yes(f,"lexicalBalanceOk")){state.add(-4,"词法括号启发式未通过");state.warn("括号平衡仅为 lexical heuristic；局部 Diff 可能误报，请结合编译和测试判断。");}
        if(yes(f,"denialCount"))state.add(-Math.min(10,n(f,"denialCount")*2),"请求被拒绝");
        if(yes(f,"exceptionCount")||yes(f,"unknownRequests")){state.add(-20,"执行异常或请求状态未知");state.warn("存在执行异常或未知请求状态，证据不完整。");}
        if(yes(f,"abnormalStatus")){state.add(-25,"任务异常结束");state.cap(40);state.warn("任务异常结束，需人工核对候选完整性。");}
        if(yes(f,"snapshotUnavailable")){state.add(-100,"候选快照不可用");state.cap=0;state.warn("候选快照不可用，无法审查或推荐。");}
        if(yes(f,"recoveryRequired")){state.add(-100,"工作区仍需恢复核对");state.cap=0;state.warn("工作区仍需恢复核对，禁止推荐或自动重放写入。");}
        if(yes(f,"nonempty")&&yes(f,"peerCount")){state.add((int)Math.round(f.get("fileJaccardMean").doubleValue()*5),"组内修改文件共识");if(n(f,"identicalPatchVotes")>1)state.add(Math.min(5,(n(f,"identicalPatchVotes")-1)*2),"相同补丁 SHA-256 共识");}
        int score=Math.min(state.cap,Math.max(0,state.score));
        String tier=!yes(f,"nonempty")||yes(f,"snapshotUnavailable")?"REJECT":score>=75?"HIGH":score>=55?"MEDIUM":score>=25?"LOW":"REJECT";
        boolean recommended=score>=70&&yes(f,"validUnifiedDiff")&&yes(f,"testsPassed")&&!yes(f,"unknownReceipts")&&!yes(f,"abnormalStatus")&&!yes(f,"allDeletion")&&!yes(f,"oversized")&&!yes(f,"exceptionCount")&&!yes(f,"unknownRequests")&&!yes(f,"visualStale")&&!yes(f,"recoveryRequired")&&!(yes(f,"visualPresent")&&!yes(f,"visualPassed"));
        return new PatchVerifierScore(VERSION,score,tier,recommended,List.copyOf(state.signals),List.copyOf(state.warnings),Collections.unmodifiableMap(f));
    }
    private static class ScoreState {
        int score=20,cap=100;final List<String> signals=new ArrayList<>(List.of("基础评分 +20")),warnings=new ArrayList<>();
        void add(int points,String label){score+=points;signals.add(label+" "+(points>=0?"+":"")+points);}
        void cap(int value){cap=Math.min(cap,value);}void warn(String value){warnings.add(value);}
    }
    private static boolean failed(Object status){return Set.of("FAILED","UNSTABLE","TEST_CHANGED").contains(upper(status));}
    private static String featureKey(Map<String,Number> features){return features.keySet().stream().sorted().map(k->k+"="+features.get(k)).collect(java.util.stream.Collectors.joining("|"));}
    private static int sum(List<? extends Map<String,?>> items,String key){return items.stream().mapToInt(i->count(i.get(key))).sum();}
    private static String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
    private static int n(Map<String,Number> f,String key){return f.get(key).intValue();}private static boolean yes(Map<String,Number> f,String key){return n(f,key)>0;}
    private static void put(Map<String,Number> f,String key,boolean value){f.put(key,value?1:0);}
    private static int count(Object value){return value instanceof Number n&&Double.isFinite(n.doubleValue())&&n.doubleValue()>=0?(int)Math.min(1_000_000,Math.floor(n.doubleValue())):0;}
    private static String text(Object value){return value instanceof String s?s:"";}private static String upper(Object value){return text(value).toUpperCase(Locale.ROOT);}
    private static Object first(Map<String,?> value,String... keys){for(String key:keys)if(value.get(key)!=null)return value.get(key);return null;}
    @SuppressWarnings("unchecked") private static Map<String,?> map(Object value){return value instanceof Map<?,?> m?(Map<String,?>)m:Map.of();}
    private static List<?> list(Object value){return value instanceof List<?> l?l:List.of();}
}
