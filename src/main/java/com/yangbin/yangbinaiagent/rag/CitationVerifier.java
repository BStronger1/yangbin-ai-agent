package com.yangbin.yangbinaiagent.rag;
import org.springframework.stereotype.Component;
import java.util.*;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.regex.Pattern;

/** Lexical span support check, not an entailment model or a guarantee of factual correctness. */
@Component
public class CitationVerifier {
    public record EvidenceChunk(String id,String source,String content,String modality,int pageNo) {
        public EvidenceChunk(String id,String source,String content){this(id,source,content,null,0);}
    }
    public record EvidenceSpan(String sentence,List<String> citationIds,double supportScore,boolean supported,int start,int end,List<String> unsupportedNumericValues) {
        public EvidenceSpan(String sentence,List<String> citationIds,double supportScore,boolean supported,int start,int end){this(sentence,citationIds,supportScore,supported,start,end,List.of());}
    }
    public record Report(List<String> invalidCitations,List<String> ungroundedSentences,double faithfulnessScore,
                         int citedSentenceCount,int supportedSentenceCount,List<EvidenceSpan> evidenceSpans) {}
    private static final Pattern CITATION=Pattern.compile("\\[(?:资料)?(\\d+)\\]");
    // Version/identifier substrings (v0.4.2, ERR_504) are deliberately excluded.
    private static final Pattern NUMERIC=Pattern.compile("(?<![A-Za-z0-9_.])([$€£¥￥]?)\\s*([+-]?(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?)(?:\\s*(%|ms|μs|us|ns|seconds?|secs?|minutes?|mins?|hours?|hrs?|kg|mg|gb|mb|kb|tb|hz|khz|mhz|ghz|usd|eur|cny|million|billion|thousand|万元|亿元|毫秒|秒|分钟|小时|元|万|亿|k|m|b|s|g))?(?![A-Za-z0-9_]|\\.\\d)",Pattern.CASE_INSENSITIVE);
    private record NumericValue(String raw,String currency,String value,String unit,boolean metric) {}
    private static String normalized(String text){return Normalizer.normalize(text==null?"":text,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);}
    private static List<NumericValue> numericValues(String text){
        var values=new ArrayList<NumericValue>();var matcher=NUMERIC.matcher(normalized(text));
        while(matcher.find()){
            String currency=matcher.group(1),number=matcher.group(2),unit=matcher.group(3)==null?"":matcher.group(3);
            String value=new BigDecimal(number.replace(",","")).stripTrailingZeros().toPlainString();
            values.add(new NumericValue(matcher.group().trim(),currency,value,unit,!currency.isEmpty()||!unit.isEmpty()||number.contains(".")));
        }
        return values;
    }
    private static boolean markerPresent(String text,String marker){
        if(marker.isEmpty())return true;
        return Pattern.compile("(?<![a-z])"+Pattern.quote(marker)+"(?![a-z])").matcher(normalized(text)).find();
    }
    private static boolean supportsNumber(EvidenceChunk chunk,NumericValue claim){
        for(var value:numericValues(chunk.content())){
            if(!value.value().equals(claim.value()))continue;
            // Table headers often carry the unit once; do not require repeating it in every cell.
            boolean currency=claim.currency().isEmpty()||claim.currency().equals(value.currency())
                ||(value.currency().isEmpty()&&markerPresent(chunk.content(),claim.currency()));
            boolean unit=claim.unit().isEmpty()||claim.unit().equals(value.unit())
                ||(value.unit().isEmpty()&&markerPresent(chunk.content(),claim.unit()));
            if(currency&&unit)return true;
        }
        return false;
    }
    private static List<String> unsupportedNumbers(String claim,List<EvidenceChunk> cited){
        boolean structured=cited.stream().anyMatch(c->"table".equals(c.modality())||"figure".equals(c.modality()));
        return numericValues(claim).stream().filter(n->structured||n.metric())
            .filter(n->cited.stream().noneMatch(c->supportsNumber(c,n))).map(NumericValue::raw).distinct().toList();
    }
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
            String sentence=text.substring(bounds[0],bounds[1]);var citations=CITATION.matcher(sentence);var ids=new ArrayList<String>();var sourceTerms=new HashSet<String>();var citedChunks=new ArrayList<EvidenceChunk>();boolean bad=false;
            while(citations.find()){
                String raw=citations.group();int index;try{index=Integer.parseInt(citations.group(1))-1;}catch(NumberFormatException ex){index=-1;}
                if(index<0||index>=evidence.size()){invalid.add(raw);bad=true;}
                else{var chunk=evidence.get(index);if(chunk==null){invalid.add(raw);bad=true;}else{ids.add(chunk.id()==null?String.valueOf(index+1):chunk.id());sourceTerms.addAll(terms(chunk.content()));citedChunks.add(chunk);}}
            }
            if(ids.isEmpty()&&!bad)continue;cited++;var claimTerms=terms(CITATION.matcher(sentence).replaceAll(""));
            var unsupportedNumeric=unsupportedNumbers(CITATION.matcher(sentence).replaceAll(""),citedChunks);
            double score=claimTerms.isEmpty()?0:claimTerms.stream().filter(sourceTerms::contains).count()/(double)claimTerms.size();boolean grounded=!bad&&score>=0.55&&unsupportedNumeric.isEmpty();
            if(grounded)supported++;else unsupported.add(sentence.trim());
            spans.add(new EvidenceSpan(sentence.trim(),List.copyOf(ids),score,grounded,bounds[0],bounds[1],unsupportedNumeric));
        }
        return new Report(List.copyOf(invalid),List.copyOf(unsupported),cited==0?0:supported/(double)cited,cited,supported,List.copyOf(spans));
    }
}
