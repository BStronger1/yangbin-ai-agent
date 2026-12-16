package com.yangbin.yangbinaiagent.coding;

import java.util.*;

/** Converts observed product evidence only; never executes a patch or trusts a model's self-score. */
final class CodingCandidateVerifier {
    private CodingCandidateVerifier() {}

    static Map<String,Object> input(CodingService.Session session, CodingService.Turn turn,
                                    List<CodingService.Change> changes, boolean unavailable) {
        var result=new LinkedHashMap<String,Object>();
        result.put("id",turn.id);result.put("status",turn.status);
        result.put("recoveryRequired",turn.recoveryRequired);
        String diff=diff(changes);
        // Bound persisted scoring input; a truncated diff must never masquerade as a complete candidate.
        if(diff.length()>2_000_000){unavailable=true;diff="";}
        result.put("diff",diff);result.put("snapshotUnavailable",unavailable);
        var receipts=new ArrayList<Map<String,Object>>();
        int usageCount=0,denials=0,exceptions=0;
        var requests=new HashSet<String>();var unknownRequests=new HashSet<String>();
        var receiptIds=new HashSet<String>();
        int position=0,lastWrite=-1,lastAfterVisual=-1;
        for(var event:session.events) {
            if(!turn.id.equals(event.get("turnId")))continue;
            position++;
            String type=Objects.toString(event.get("type"),"");
            if(type.equals("visual_check")&&"after".equals(event.get("phase")))lastAfterVisual=position;
            if(Set.of("tool_start","tool_end","tool_settlement").contains(type)&&Set.of("write","edit","git_rollback","bash","start","preview","stop").contains(Objects.toString(event.get("toolName"),"")))lastWrite=position;
            if(type.equals("repair_verification"))result.put("verification",event);
            if(type.equals("usage"))usageCount++;
            if(type.equals("model_attempt")) {
                String attempt=Objects.toString(event.get("attemptId"),""),phase=Objects.toString(event.get("phase"),"");
                if(!attempt.isEmpty()&&Boolean.TRUE.equals(event.get("sent")))requests.add(attempt);
                if(phase.equals("LOCAL_REJECTED"))denials++;
                if(Set.of("STREAM_INTERRUPTED","DELIVERY_UNKNOWN").contains(phase))unknownRequests.add(attempt);
            }
            if(type.equals("approval_resolved")&&Boolean.FALSE.equals(event.get("approved")))denials++;
            if(type.equals("error")||type.equals("tool_settlement")&&Set.of("UNKNOWN_EFFECT","TOOL_ERROR","CANCELLED").contains(Objects.toString(event.get("errorClass"),"")))exceptions++;
            if(type.equals("tool_settlement")&&"DENIED".equals(event.get("errorClass")))denials++;
            var observed=new ArrayList<Map<String,Object>>();collectReceipt(event,observed);
            if(type.equals("tool_settlement")&&"UNKNOWN_EFFECT".equals(event.get("outcome"))&&event.get("mutationReceipt")==null)
                observed.add(Map.of("effect","UNKNOWN"));
            for(var receipt:observed)if(receiptIds.add(Objects.toString(event.get("toolCallId"),"event-"+position)+":"+receipt.get("effect")))receipts.add(receipt);
        }
        result.put("receipts",receipts);
        result.put("telemetry",Map.of("requestCount",requests.isEmpty()?usageCount:requests.size(),"denialCount",denials,"exceptionCount",exceptions,"unknownRequests",unknownRequests.size()));
        if(turn.visualSelfHeal!=null) {
            var check=turn.visualSelfHeal.after()!=null?turn.visualSelfHeal.after():turn.visualSelfHeal.before();
            if(check!=null)result.put("visualCheck",Map.of("passed",check.passed(),"issueCount",check.overflowCount()+check.consoleErrorCount()+check.brokenImageCount(),
                "stale",turn.visualSelfHeal.after()==null||lastAfterVisual<0||lastWrite>lastAfterVisual));
        }
        return result;
    }

    private static void collectReceipt(Map<?,?> event,List<Map<String,Object>> receipts) {
        for(String key:List.of("mutationReceipt","receipt"))if(event.get(key) instanceof Map<?,?> receipt) {
            String effect=Objects.toString(receipt.get("effect"),"");
            if(Set.of("COMMITTED","NO_EFFECT","UNKNOWN").contains(effect))receipts.add(Map.of("effect",effect));
        }
        if(event.get("result") instanceof Map<?,?> nested)collectReceipt(nested,receipts);
    }

    static String diff(List<CodingService.Change> changes) {
        var out=new StringBuilder();
        for(var change:changes.stream().sorted(Comparator.comparing(CodingService.Change::path)).toList()) {
            if(Objects.equals(change.before(),change.after()))continue;
            List<String> before=lines(change.before()),after=lines(change.after());
            int start=0,end=0;
            while(start<before.size()&&start<after.size()&&before.get(start).equals(after.get(start)))start++;
            while(end<before.size()-start&&end<after.size()-start&&before.get(before.size()-1-end).equals(after.get(after.size()-1-end)))end++;
            // A final-newline-only change is still a nonempty candidate.
            if(start==before.size()&&start==after.size()&&start>0){start--;end=0;}
            int oldCount=before.size()-start-end,newCount=after.size()-start-end;
            out.append("diff --git a/").append(change.path()).append(" b/").append(change.path()).append('\n');
            out.append("--- ").append(change.before()==null?"/dev/null":"a/"+change.path()).append('\n');
            out.append("+++ ").append(change.after()==null?"/dev/null":"b/"+change.path()).append('\n');
            out.append("@@ -").append(oldCount==0?start:start+1).append(',').append(oldCount).append(" +")
                .append(newCount==0?start:start+1).append(',').append(newCount).append(" @@\n");
            for(int i=start;i<before.size()-end;i++)appendLine(out,'-',before.get(i),i==before.size()-1,change.before());
            for(int i=start;i<after.size()-end;i++)appendLine(out,'+',after.get(i),i==after.size()-1,change.after());
        }
        return out.toString();
    }
    private static List<String> lines(String text) {
        if(text==null||text.isEmpty())return List.of();
        var lines=new ArrayList<>(Arrays.asList(text.split("\n",-1)));
        if(lines.getLast().isEmpty())lines.removeLast();
        return lines;
    }
    private static void appendLine(StringBuilder out,char prefix,String line,boolean last,String content) {
        out.append(prefix).append(line).append('\n');
        if(last&&content!=null&&!content.endsWith("\n"))out.append("\\ No newline at end of file\n");
    }
}
