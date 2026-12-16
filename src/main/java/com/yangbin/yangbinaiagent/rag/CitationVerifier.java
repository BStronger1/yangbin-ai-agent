package com.yangbin.yangbinaiagent.rag;
import org.springframework.stereotype.Component;
import java.util.*;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.regex.Pattern;

/**
 * Lexical/numeric support plus structured Markdown table (row, column, value) attribution.
 * Local clause windows deliberately abstain when attribution is ambiguous; this is not a
 * deep natural-language inference (NLI) model or a guarantee of factual correctness.
 */
@Component
public class CitationVerifier {
    public record EvidenceChunk(String id,String source,String content,String modality,int pageNo) {
        public EvidenceChunk(String id,String source,String content){this(id,source,content,null,0);}
    }
    public record EvidenceSpan(String sentence,List<String> citationIds,double supportScore,boolean supported,int start,int end,List<String> unsupportedNumericValues,List<String> misboundTableClaims) {
        public EvidenceSpan {
            unsupportedNumericValues=unsupportedNumericValues==null?List.of():List.copyOf(unsupportedNumericValues);
            misboundTableClaims=misboundTableClaims==null?List.of():List.copyOf(misboundTableClaims);
        }
        public EvidenceSpan(String sentence,List<String> citationIds,double supportScore,boolean supported,int start,int end){this(sentence,citationIds,supportScore,supported,start,end,List.of(),List.of());}
        public EvidenceSpan(String sentence,List<String> citationIds,double supportScore,boolean supported,int start,int end,List<String> unsupportedNumericValues){this(sentence,citationIds,supportScore,supported,start,end,unsupportedNumericValues,List.of());}
    }
    public record Report(List<String> invalidCitations,List<String> ungroundedSentences,double faithfulnessScore,
                         int citedSentenceCount,int supportedSentenceCount,List<EvidenceSpan> evidenceSpans) {}
    static final Pattern CITATION=Pattern.compile("\\[(?:资料)?(\\d+)\\]");
    // Version/identifier substrings (v0.4.2, ERR_504) are deliberately excluded.
    private static final Pattern NUMERIC=Pattern.compile("(?<![A-Za-z0-9_.])([$€£¥￥]?)\\s*([+-]?(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d+)?)(?:\\s*(%|ms|μs|us|ns|seconds?|secs?|minutes?|mins?|hours?|hrs?|kg|mg|gb|mb|kb|tb|hz|khz|mhz|ghz|usd|eur|cny|million|billion|thousand|万元|亿元|毫秒|秒|分钟|小时|元|万|亿|k|m|b|s|g))?(?![A-Za-z0-9_]|\\.\\d)",Pattern.CASE_INSENSITIVE);
    record NumericValue(String raw,String currency,String value,String unit,boolean metric) {}
    record NumericOccurrence(NumericValue number,int start,int end) {}
    record TableCell(String rowKey,String colKey,String cellText,List<NumericValue> numericValues) {}
    private record Header(String key,String currency,String unit) {}
    private record Mention(String key,int start,int end) {}
    private static final Pattern SEPARATOR=Pattern.compile(":?-{3,}:?");
    private static final Pattern HEADER_UNIT=Pattern.compile("\\s*(?:\\(([^()]*)\\)|\\[([^\\[\\]]*)\\]|[/／]\\s*([^\\s]+)|\\s+([%$€£¥￥]|ms|kg|usd|eur|cny))\\s*$",Pattern.CASE_INSENSITIVE);
    private static final Pattern CLAUSE=Pattern.compile("(?<!\\d),|,(?!\\d)|;|\\b(?:versus|vs\\.?|higher than|lower than|compared (?:with|to))\\b|高于|低于|相较于|相比",Pattern.CASE_INSENSITIVE);
    static String normalized(String text){return Normalizer.normalize(text==null?"":text,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);}
    private static List<NumericValue> numericValues(String text){
        return numericOccurrences(text).stream().map(NumericOccurrence::number).toList();
    }
    static List<NumericOccurrence> numericOccurrences(String text){
        var values=new ArrayList<NumericOccurrence>();var matcher=NUMERIC.matcher(normalized(text));
        while(matcher.find()){
            String currency=matcher.group(1),number=matcher.group(2),unit=matcher.group(3)==null?"":matcher.group(3);
            String value=new BigDecimal(number.replace(",","")).stripTrailingZeros().toPlainString();
            values.add(new NumericOccurrence(new NumericValue(matcher.group().trim(),currency,value,unit,!currency.isEmpty()||!unit.isEmpty()||number.contains(".")),matcher.start(),matcher.end()));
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
    /** A table requires a header followed by a Markdown delimiter row; arbitrary pipes are text. */
    static List<TableCell> tableCells(String content){
        var result=new ArrayList<TableCell>();String[] lines=normalized(content).split("\\R");
        for(int i=0;i+1<lines.length;i++){
            var columns=pipeCells(lines[i]);var delimiter=pipeCells(lines[i+1]);
            if(columns.size()<2||columns.size()!=delimiter.size()||!separatorRow(delimiter))continue;
            var headers=columns.stream().map(CitationVerifier::header).toList();
            int row=i+2;
            while(row<lines.length){
                var cells=pipeCells(lines[row]);
                // Some extracted PDFs repeat delimiter rows in the body; never treat them as data.
                if(!cells.isEmpty()&&cells.stream().allMatch(c->SEPARATOR.matcher(c).matches())){row++;continue;}
                if(cells.size()!=columns.size())break;
                // Adjacent tables need not have a blank line between them.
                if(row+1<lines.length&&separatorRow(pipeCells(lines[row+1]))
                    &&cells.subList(1,cells.size()).stream().allMatch(c->numericValues(c).isEmpty()))break;
                String rowKey=cleanLabel(cells.getFirst());
                if(!rowKey.isEmpty())for(int col=1;col<cells.size();col++){
                    var h=headers.get(col);String cell=cells.get(col);
                    var numbers=numericValues(cell).stream().map(n->new NumericValue(n.raw(),
                        n.currency().isEmpty()?h.currency():n.currency(),n.value(),
                        n.unit().isEmpty()?h.unit():n.unit(),n.metric())).toList();
                    result.add(new TableCell(rowKey,h.key(),cell,numbers));
                }
                row++;
            }
            i=Math.max(i+1,row-1);
        }
        return result;
    }
    private static List<String> pipeCells(String line){
        String value=line.trim();if(value.indexOf('|')<0)return List.of();
        var cells=new ArrayList<String>();var cell=new StringBuilder();boolean escaped=false;
        for(int i=0;i<value.length();i++){
            char ch=value.charAt(i);
            if(escaped){if(ch!='|')cell.append('\\');cell.append(ch);escaped=false;}
            else if(ch=='\\')escaped=true;
            else if(ch=='|'){cells.add(cell.toString().trim());cell.setLength(0);}
            else cell.append(ch);
        }
        if(escaped)cell.append('\\');cells.add(cell.toString().trim());
        if(value.startsWith("|"))cells.removeFirst();
        if(value.endsWith("|")&&!value.endsWith("\\|"))cells.removeLast();
        return cells;
    }
    private static boolean separatorRow(List<String> cells){return cells.size()>=2&&cells.stream().allMatch(c->SEPARATOR.matcher(c).matches());}
    private static String cleanLabel(String text){return normalized(text).replaceAll("^[*`_]+|[*`_]+$","").replaceAll("\\s+"," ").trim();}
    private static Header header(String text){
        String label=cleanLabel(text),currency="",unit="";var matcher=HEADER_UNIT.matcher(label);
        if(matcher.find()){
            String candidate="";for(int i=1;i<=4;i++)if(matcher.group(i)!=null)candidate=matcher.group(i).trim();
            var parsed=numericValues(candidate.matches("[$€£¥￥]")?candidate+"1":"1 "+candidate);
            if(parsed.size()==1&&(!parsed.getFirst().currency().isEmpty()||!parsed.getFirst().unit().isEmpty())){
                currency=parsed.getFirst().currency();unit=parsed.getFirst().unit();label=label.substring(0,matcher.start()).trim();
            }
        }
        return new Header(label,currency,unit);
    }
    private static List<Mention> mentions(String text,Collection<String> keys){
        var result=new ArrayList<Mention>();
        for(String key:keys){
            if(key.isBlank())continue;
            String left=Character.isLetterOrDigit(key.charAt(0))&&key.charAt(0)<128?"(?<![a-z0-9_])":"";
            char last=key.charAt(key.length()-1);String right=Character.isLetterOrDigit(last)&&last<128?"(?![a-z0-9_])":"";
            var matcher=Pattern.compile(left+Pattern.quote(key)+right).matcher(text);
            while(matcher.find())result.add(new Mention(key,matcher.start(),matcher.end()));
        }
        // Prefer a full label over a contained short label, e.g. A / A Plus or 实验 / 实验组.
        return result.stream().filter(m->result.stream().noneMatch(other->other.start()<=m.start()&&other.end()>=m.end()
            &&other.end()-other.start()>m.end()-m.start())).sorted(Comparator.comparingInt(Mention::start)).toList();
    }
    private static Mention localMention(String clause,List<Mention> mentions,NumericOccurrence number,List<NumericOccurrence> numbers){
        if(mentions.isEmpty())return null;
        if(mentions.stream().map(Mention::key).distinct().count()==1)return mentions.getFirst();
        int firstNumber=numbers.getFirst().start(),lastNumber=numbers.getLast().end();
        // "A and B: 96, 93" and "accuracy / recall: 96, 91" require semantic/list alignment.
        if(mentions.stream().allMatch(m->m.end()<=firstNumber)||mentions.stream().allMatch(m->m.start()>=lastNumber))return null;
        Mention preceding=null,following=null;
        for(var mention:mentions){
            if(mention.end()<=number.start())preceding=mention;
            else if(mention.start()>=number.end()&&following==null)following=mention;
        }
        // Explicit postposed attribution: "96% for Alpha and 93% for Beta".
        if(following!=null&&clause.substring(number.end(),following.start()).matches("\\s*(?:for|of|对应|属于)\\s*"))return following;
        return preceding!=null?preceding:following;
    }
    static String unitKey(String unit){return switch(unit){
        case "seconds","second","secs","sec","秒" -> "s";
        case "毫秒" -> "ms";
        case "minutes","minute","mins","min","分钟" -> "min";
        case "hours","hour","hrs","hr","小时" -> "h";
        case "元" -> "cny";
        case "us" -> "μs";
        default -> unit;
    };}
    static String currencyUnit(String currency){return switch(currency){case "$" -> "usd";case "€" -> "eur";case "£" -> "gbp";case "¥","￥" -> "cny";default -> "";};}
    private static boolean sameTableNumber(NumericValue claim,NumericValue value){
        if(!claim.value().equals(value.value()))return false;
        boolean currency=claim.currency().isEmpty()||claim.currency().equals(value.currency())
            ||currencyUnit(claim.currency()).equals(unitKey(value.unit()));
        boolean unit=claim.unit().isEmpty()||unitKey(claim.unit()).equals(unitKey(value.unit()))
            ||unitKey(claim.unit()).equals(currencyUnit(value.currency()));
        return currency&&unit;
    }
    private static List<String> misboundTableClaims(String claim,List<EvidenceChunk> chunks){
        return misboundCells(claim,chunks.stream().flatMap(c->tableCells(c.content()).stream()).toList());
    }
    // Claim-level verification reuses the parsed cells across clauses of the same answer.
    static List<String> misboundCells(String claim,List<TableCell> cells){
        if(cells.isEmpty())return List.of();
        String text=normalized(claim).replaceAll("\\s+"," ");var rowKeys=new LinkedHashSet<String>();var colKeys=new LinkedHashSet<String>();
        cells.forEach(c->{rowKeys.add(c.rowKey());colKeys.add(c.colKey());});
        var allRows=mentions(text,rowKeys);var uniqueRows=allRows.stream().map(Mention::key).distinct().toList();
        var failures=new LinkedHashSet<String>();
        for(String clause:CLAUSE.split(text)){
            var rows=mentions(clause,rowKeys);var columns=mentions(clause,colKeys);
            var numbers=numericOccurrences(clause).stream().filter(n->rows.stream().noneMatch(m->m.start()<n.end()&&m.end()>n.start())
                &&columns.stream().noneMatch(m->m.start()<n.end()&&m.end()>n.start())).toList();
            for(var occurrence:numbers){
                var row=localMention(clause,rows,occurrence,numbers);String rowKey=row==null?null:row.key();
                // A sole named row can carry over into a following comma-separated column claim.
                if(rowKey==null&&rows.isEmpty()&&!columns.isEmpty()&&uniqueRows.size()==1)rowKey=uniqueRows.getFirst();
                if(rowKey==null)continue;
                var column=localMention(clause,columns,occurrence,numbers);String colKey=column==null?null:column.key();
                var number=occurrence.number();String expectedRow=rowKey;
                boolean exists=cells.stream().flatMap(c->c.numericValues().stream()).anyMatch(n->n.value().equals(number.value()));
                boolean belongs=cells.stream().filter(c->c.rowKey().equals(expectedRow)&&(colKey==null||c.colKey().equals(colKey)))
                    .flatMap(c->c.numericValues().stream()).anyMatch(n->sameTableNumber(number,n));
                if(exists&&!belongs)failures.add("row="+rowKey+", col="+(colKey==null?"*":colKey)+", value="+number.raw());
            }
        }
        return List.copyOf(failures);
    }
    private static final Set<String> STOP=Set.of("the","a","an","is","are","to","of","in","and","for","with","的","是","了","在","和","与","为","可","以");
    Set<String> terms(String s){var terms=new HashSet<>(HybridRetrievalEngine.tokenize(Normalizer.normalize(s==null?"":s,Normalizer.Form.NFKC)));terms.removeAll(STOP);return terms;}
    /** Preserve input offsets and bind citations after punctuation to the preceding claim. */
    List<int[]> sentences(String text){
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
            var misbound=misboundTableClaims(CITATION.matcher(sentence).replaceAll(""),citedChunks);
            double score=claimTerms.isEmpty()?0:claimTerms.stream().filter(sourceTerms::contains).count()/(double)claimTerms.size();boolean grounded=!bad&&score>=0.55&&unsupportedNumeric.isEmpty()&&misbound.isEmpty();
            if(grounded)supported++;else unsupported.add(sentence.trim());
            spans.add(new EvidenceSpan(sentence.trim(),List.copyOf(ids),score,grounded,bounds[0],bounds[1],unsupportedNumeric,misbound));
        }
        return new Report(List.copyOf(invalid),List.copyOf(unsupported),cited==0?0:supported/(double)cited,cited,supported,List.copyOf(spans));
    }
}
