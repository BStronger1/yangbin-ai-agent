package com.yangbin.yangbinaiagent.memory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Offline benchmark bridge. Input: query, row count, then shuffled id/key/text/fact-time TSV.
 * No split, scenario, labels, expected mode or relevance IDs cross the input boundary. */
public final class HmmemAdaptiveProbe {
    private record Row(String id, double score, List<String> path) {}
    private record Output(String mode, List<Row> rows) {}
    private static final class Flat {
        final List<MemoryService.Item> items;
        final List<Map<String,Integer>> terms=new ArrayList<>();
        final Map<String,Integer> df=new HashMap<>();
        final int[] lengths;
        final double mean;
        Flat(List<MemoryService.Item> items) {
            this.items=items;
            lengths=new int[items.size()];
            for (var item:items) {
                var tf=HmmemLiteGraph.tokenize(item.key+" "+item.content);
                lengths[terms.size()]=tf.values().stream().mapToInt(Integer::intValue).sum();
                tf.keySet().forEach(t -> df.merge(t,1,Integer::sum)); terms.add(tf);
            }
            mean=Math.max(1,Arrays.stream(lengths).average().orElse(1));
        }
        Output rank(String query) {
            var keys=HmmemLiteGraph.tokenize(query).keySet(); var rows=new ArrayList<Row>();
            for(int i=0;i<items.size();i++) {
                double score=0;
                for(String key:keys) {
                    int tf=terms.get(i).getOrDefault(key,0);
                    if(tf==0) continue;
                    int freq=df.get(key);
                    score+=Math.log(1+(items.size()-freq+.5)/(freq+.5))*tf*2.5/(tf+1.5*(.25+.75*lengths[i]/mean));
                }
                String id=items.get(i).id;
                if(score>0) rows.add(new Row(id,score,List.of(id)));
            }
            rows.sort(Comparator.comparingDouble(Row::score).reversed().thenComparing(Row::id));
            return new Output("flat",rows.stream().limit(3).toList());
        }
    }
    private static Output run(int arm,Flat flat,HmmemLiteGraph graph,String query) {
        if(arm==0) return flat.rank(query);
        var result=arm==1 ? new HmmemLiteGraph.AdaptiveRankResult(graph.rank(query,flat.items),null)
                          : graph.rankAdaptive(query,flat.items);
        return new Output(arm==1 ? "static" : result.gate().mode(), result.items().stream()
                .filter(r -> r.supersededBy()==null).limit(3).map(r -> new Row(r.item().id,r.score(),r.evidencePath())).toList());
    }
    public static void main(String[] args) throws IOException {
        var reader=new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8));
        for(String query;(query=reader.readLine())!=null;) {
            int size=Integer.parseInt(reader.readLine()); var items=new ArrayList<MemoryService.Item>();
            for(int i=0;i<size;i++) {
                String[] fields=reader.readLine().split("\t",-1);
                var row=new MemoryService.Item(); row.id=fields[0]; row.key=fields[1]; row.content=fields[2];
                row.updatedAt=fields[3]; row.status="ACTIVE"; row.kind="FACT"; row.version=1; items.add(row);
            }
            var flat=new Flat(items); var graph=new HmmemLiteGraph(); graph.analyze(items);
            var elapsed=new long[3][9]; var outputs=new Output[3];
            for(int rep=-3;rep<9;rep++) for(int j=0;j<3;j++) {
                int arm=(rep+3+j)%3;
                long start=System.nanoTime(); var out=run(arm,flat,graph,query); long ns=System.nanoTime()-start;
                if(rep>=0) elapsed[arm][rep]=ns;
                if(outputs[arm]!=null && !out.equals(outputs[arm])) throw new AssertionError("non-deterministic rank");
                outputs[arm]=out;
            }
            for(int arm=0;arm<3;arm++) {
                Arrays.sort(elapsed[arm]); var out=outputs[arm];
                var line=new StringBuilder(out.mode()).append(' ').append(elapsed[arm][4]);
                for(var row:out.rows()) line.append(' ').append(String.join(",",row.path()));
                System.out.println(line);
            }
        }
    }
}
