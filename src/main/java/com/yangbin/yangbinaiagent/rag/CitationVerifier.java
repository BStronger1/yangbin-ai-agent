package com.yangbin.yangbinaiagent.rag;
import org.springframework.stereotype.Component;
import java.util.*;
import java.util.regex.Pattern;

/** Lexical span support check, not an entailment model or a guarantee of factual correctness. */
@Component
public class CitationVerifier {
    public record EvidenceChunk(String id,String source,String content) {}
    public record EvidenceSpan(String sentence,List<String> citationIds,double supportScore,boolean supported,int start,int end) {}
    public record Report(List<String> invalidCitations,List<String> ungroundedSentences,double faithfulnessScore,
                         int citedSentenceCount,int supportedSentenceCount,List<EvidenceSpan> evidenceSpans) {}
    private static final Pattern CITATION=Pattern.compile("\\[(?:资料)?(\\d+)\\]");
    private static final Set<String> STOP=Set.of("the","a","an","is","are","to","of","in","and","for","with","的","是","了","在","和","与","为","可","以");
    private Set<String> terms(String s){var terms=new HashSet<>(HybridRetrievalEngine.tokenize(s));terms.removeAll(STOP);return terms;}
    /** Preserve input offsets and bind citations after punctuation to the preceding claim. */
    private List<int[]> sentences(String text){
        var spans=new ArrayList<int[]>();int start=0,i=0;
        while(i<text.length()){
            char ch=text.charAt(i);boolean terminator="。！？!?\n".indexOf(ch)>=0
                ||(ch=='.'&&(i+1==text.length()||Character.isWhitespace(text.charAt(i+1))||text.charAt(i+1)=='['));
            if(!terminator){i++;continue;}
            int end=i+1;while(end<text.length()&&"。！？!?".indexOf(text.charAt(end))>=0)end++;
            int cursor=end;
            while(cursor<text.length()){
                while(cursor<text.length()&&Character.isWhitespace(text.charAt(cursor)))cursor++;
                var citation=CITATION.matcher(text);citation.region(cursor,text.length());
                if(!citation.lookingAt())break;
                end=citation.end();cursor=end;
            }
            spans.add(new int[]{start,end});start=end;i=end;
        }
        if(start<text.length())spans.add(new int[]{start,text.length()});return spans;
    }
    public Report verify(String answer,List<EvidenceChunk> chunks){
        String text=answer==null?"":answer;List<EvidenceChunk> evidence=chunks==null?List.of():chunks;
        var invalid=new LinkedHashSet<String>();var unsupported=new ArrayList<String>();var spans=new ArrayList<EvidenceSpan>();int cited=0,supported=0;
        for(var bounds:sentences(text)){
            String sentence=text.substring(bounds[0],bounds[1]);var citations=CITATION.matcher(sentence);var ids=new ArrayList<String>();var sourceTerms=new HashSet<String>();boolean bad=false;
            while(citations.find()){
                String raw=citations.group();int index;try{index=Integer.parseInt(citations.group(1))-1;}catch(NumberFormatException ex){index=-1;}
                if(index<0||index>=evidence.size()){invalid.add(raw);bad=true;}
                else{var chunk=evidence.get(index);if(chunk==null){invalid.add(raw);bad=true;}else{ids.add(chunk.id()==null?String.valueOf(index+1):chunk.id());sourceTerms.addAll(terms(chunk.content()));}}
            }
            if(ids.isEmpty()&&!bad)continue;cited++;var claimTerms=terms(CITATION.matcher(sentence).replaceAll(""));
            double score=claimTerms.isEmpty()?0:claimTerms.stream().filter(sourceTerms::contains).count()/(double)claimTerms.size();boolean grounded=!bad&&score>=0.55;
            if(grounded)supported++;else unsupported.add(sentence.trim());
            spans.add(new EvidenceSpan(sentence.trim(),List.copyOf(ids),score,grounded,bounds[0],bounds[1]));
        }
        return new Report(List.copyOf(invalid),List.copyOf(unsupported),cited==0?0:supported/(double)cited,cited,supported,List.copyOf(spans));
    }
}
