package com.yangbin.yangbinaiagent.rag;

import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.regex.Pattern;

/** Owner-scoped lexical index and deterministic fusion. No network access unless explicitly configured. */
@Component
public class HybridRetrievalEngine implements Reranker {
    public enum Mode { DENSE_ONLY, BM25_ONLY, HYBRID_RRF, HYBRID_RRF_RERANK;
        public static Mode parse(String value) { try {return valueOf(value.toUpperCase(Locale.ROOT));} catch(Exception e) {throw new IllegalArgumentException("Unknown retrieval mode");} }
    }
    public record SearchHit(Document document,double finalScore,double denseScore,double bm25Score,double rrfScore,
                            double rerankScore,String retrievalMode,String citationId,String sectionHeading,int offset,
                            String modality,int pageNo,String previewAssetId,String caption) {
        public SearchHit(Document document,double finalScore,double denseScore,double bm25Score,double rrfScore,
                         double rerankScore,String retrievalMode,String citationId,String sectionHeading,int offset){
            this(document,finalScore,denseScore,bm25Score,rrfScore,rerankScore,retrievalMode,citationId,sectionHeading,offset,
                documentModality(document),numberMetadata(document,"pageNo"),stringMetadata(document,"previewAssetId"),stringMetadata(document,"caption"));
        }
    }
    private record IndexedChunk(Document document,Map<String,Integer> frequencies,int length) {}
    private static final Pattern TOKENS=Pattern.compile("/?[A-Za-z0-9][A-Za-z0-9_./-]*|[\\p{IsHan}]+");
    private static final Pattern CAMEL=Pattern.compile("([a-z])([A-Z])");
    private static final Pattern PARTS=Pattern.compile("[^a-z0-9]+");
    private static final Pattern TRAILING_DOTS=Pattern.compile("[.]+$");
    private static final Pattern HEADING=Pattern.compile("(?m)^#{1,3}[ \\t]+(.+)$");
    private static final Set<String> MODALITIES=Set.of("all","text","table","figure","ocr_page");
    private static final Pattern TABLE_INTENT=Pattern.compile("表格|数据表|指标|报表|财务表|表[中内里0-9]|(?:^|\\s)表(?:\\s|$)|\\btables?\\b",Pattern.CASE_INSENSITIVE);
    private static final Pattern FIGURE_INTENT=Pattern.compile("图表|曲线|架构图|流程图|截图|图[中内里0-9]|(?:^|\\s)图(?:\\s|$)|\\b(?:charts?|figures?|diagrams?)\\b",Pattern.CASE_INSENSITIVE);
    private final ReentrantReadWriteLock lock=new ReentrantReadWriteLock();
    private final Map<String,IndexedChunk> chunks=new LinkedHashMap<>();
    private final Map<String,Set<String>> inverted=new HashMap<>();
    private record LexicalFeatures(String lower,Set<String> tokens,Map<String,int[]> offsets) {}
    // Immutable text features only: cache neither permissions nor query-dependent scores.
    private final Map<String,LexicalFeatures> featureCache=new LinkedHashMap<>(256,0.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<String,LexicalFeatures> eldest){return size()>512;}
    };
    private static int[] offsets(String text,String term){
        int[] result=new int[8];int size=0;
        for(int at=text.indexOf(term);at>=0;at=text.indexOf(term,at+Math.max(1,term.length()))){
            if(size==result.length)result=Arrays.copyOf(result,size*2);result[size++]=at;
        }
        return Arrays.copyOf(result,size);
    }
    private LexicalFeatures features(String text){
        String input=text==null?"":text;
        synchronized(featureCache){return featureCache.computeIfAbsent(input,t->{
            String lower=t.toLowerCase(Locale.ROOT);var tokens=Set.copyOf(tokenize(t));var positions=new HashMap<String,int[]>();
            for(String token:tokens)positions.put(token,offsets(lower,token));
            return new LexicalFeatures(lower,tokens,Map.copyOf(positions));
        });}
    }
    /** Exact smallest covering range over sorted occurrence lists, without occurrence objects or sorting. */
    private static int minimumSpan(String[] terms,LexicalFeatures feature){
        int[][] lists=new int[terms.length][];int required=0,max=0;
        for(String term:terms){int[] occurrences=feature.offsets.get(term);
            if(occurrences==null)occurrences=offsets(feature.lower,term);
            if(occurrences.length>0){lists[required++]=occurrences;max=Math.max(max,occurrences[0]);}
        }
        if(required<2)return -1;
        int[] cursors=new int[required];int best=Integer.MAX_VALUE;
        while(true){
            int min=Integer.MAX_VALUE,which=0;
            for(int i=0;i<required;i++){int value=lists[i][cursors[i]];if(value<min){min=value;which=i;}}
            best=Math.min(best,max-min+1);
            if(++cursors[which]>=lists[which].length)return best;
            max=Math.max(max,lists[which][cursors[which]]);
        }
    }
    private final Reranker remote;
    public HybridRetrievalEngine(){remote=null;}
    @Autowired public HybridRetrievalEngine(@Value("${app.rag.reranker.url:}") String url){remote=url==null||url.isBlank()?null:new HttpOnnxReranker(url,this);}
    public boolean hasIndexedChunks(){lock.readLock().lock();try{return !chunks.isEmpty();}finally{lock.readLock().unlock();}}
    public int indexedChunkCount(){lock.readLock().lock();try{return chunks.size();}finally{lock.readLock().unlock();}}
    public static List<String> tokenize(String text){
        var result=new ArrayList<String>(); var m=TOKENS.matcher(text==null?"":text);
        while(m.find()) {String raw=TRAILING_DOTS.matcher(m.group()).replaceAll(""),s=raw.toLowerCase(Locale.ROOT);
            if(Character.UnicodeScript.of(s.codePointAt(0))==Character.UnicodeScript.HAN){
                int[] cp=s.codePoints().toArray();for(int i=0;i<cp.length;i++){result.add(new String(cp,i,1));if(i+1<cp.length)result.add(new String(cp,i,2));}
            }else{result.add(s);for(String part:PARTS.split(CAMEL.matcher(raw).replaceAll("$1 $2").toLowerCase(Locale.ROOT)))if(!part.isEmpty()&&!part.equals(s))result.add(part);}
        }return result;
    }
    /** Offsets always refer to the original input; complete short code fences remain together. */
    public List<Document> chunkDocument(String docId,String filename,String text,String owner){
        if(text==null||text.isEmpty())return List.of();
        var boundaries=new TreeSet<Integer>();boundaries.add(0);boundaries.add(text.length());
        var headings=new TreeMap<Integer,String>();boolean fenced=false;int pos=0;
        for(String line:text.split("(?<=\\n)",-1)){
            boolean fence=line.stripLeading().startsWith("```");
            if(!fenced&&!fence){var hm=HEADING.matcher(line.stripTrailing());if(hm.matches()){boundaries.add(pos);headings.put(pos,hm.group(1).trim());}else if(line.isBlank())boundaries.add(pos+line.length());}
            if(fence){if(!fenced)boundaries.add(pos);else boundaries.add(pos+line.length());fenced=!fenced;}
            pos+=line.length();
        }
        var out=new ArrayList<Document>();int start=0;
        while(start<text.length()){
            int hard=Math.min(text.length(),start+600),end=hard;
            Integer nextHeading=headings.higherKey(start);if(nextHeading!=null&&nextHeading<=hard)end=nextHeading;
            else if(hard<text.length()){Integer boundary=boundaries.floor(hard);if(boundary!=null&&boundary>start)end=boundary;}
            if(text.substring(start,end).isBlank()&&end<hard){
                Integer later=headings.higherKey(end);end=later!=null&&later<hard?later:hard;
            }
            if(text.length()-start<=600&&text.substring(end).isBlank())end=text.length();
            // Avoid splitting surrogate pairs at a hard boundary.
            if(end<text.length()&&end>start&&Character.isHighSurrogate(text.charAt(end-1)))end--;
            if(end<=start)end=Math.min(text.length(),start+600);
            int headingOffset=start;while(headingOffset<end&&Character.isWhitespace(text.charAt(headingOffset)))headingOffset++;
            var heading=headings.floorEntry(headingOffset);var meta=new HashMap<String,Object>();
            meta.put("filename",filename);meta.put("documentId",docId);meta.put("owner",owner);meta.put("offset",start);meta.put("chunkIndex",out.size());meta.put("sectionHeading",heading==null?"":heading.getValue());
            out.add(new Document(docId+"-"+start,text.substring(start,end),meta));
            if(end==text.length())break;
            // Overlap only inside an oversized structural block, never across section/fence boundaries.
            int next=boundaries.contains(end)?end:Math.max(start+1,end-80);
            if(next<text.length()&&Character.isLowSurrogate(text.charAt(next)))next++;
            start=next;
        }return out;
    }
    /** A table or figure is one evidence unit, including its caption and every data row. */
    public List<Document> chunkStructuredDocument(String docId,String filename,List<MultimodalDocumentParser.ParsedBlock> blocks,String owner){
        if(blocks==null||blocks.isEmpty())return List.of();
        var result=new ArrayList<Document>();int blockIndex=0,documentOffset=0;
        for(var block:blocks){
            if(block==null)throw new IllegalArgumentException("Structured block is required");
            String modality=normalizeModalityFilter(block.modality());
            if("all".equals(modality))throw new IllegalArgumentException("Block modality must be concrete");
            String caption=block.caption()==null?"":block.caption();String text=block.text()==null?"":block.text();
            String content=caption.isBlank()||text.startsWith(caption)?text:caption+"\n"+text;
            if(content.isBlank()){blockIndex++;continue;}
            String blockPrefix=docId+"-b"+(blockIndex++);
            List<Document> parts=("table".equals(modality)||"figure".equals(modality))
                ?List.of(new Document(blockPrefix,content,Map.of("offset",0)))
                :chunkDocument(blockPrefix,filename,content,owner);
            for(var part:parts){
                var metadata=new HashMap<String,Object>(part.getMetadata());
                metadata.put("documentId",docId);metadata.put("filename",filename);metadata.put("owner",owner);
                metadata.put("modality",modality);metadata.put("pageNo",block.pageNo());metadata.put("blockId",block.blockId()==null?"":block.blockId());
                metadata.put("previewAssetId",block.previewAssetId()==null?"":block.previewAssetId());metadata.put("caption",caption);
                metadata.put("sectionHeading",block.sectionHeading()==null?"":block.sectionHeading());
                if(!block.sheetName().isEmpty()) {
                    metadata.put("sheetName", block.sheetName());
                    metadata.put("rowStart", block.rowStart());
                    metadata.put("rowEnd", block.rowEnd());
                    metadata.put("truncated", block.truncated());
                }
                metadata.put("offset",documentOffset+numberMetadata(part,"offset"));metadata.put("chunkIndex",result.size());
                result.add(new Document(part.getId(),part.getText(),metadata));
            }
            documentOffset+=content.length();
        }
        return List.copyOf(result);
    }
    public static String normalizeModalityFilter(String value){
        String normalized=value==null||value.isBlank()?"all":value.trim().toLowerCase(Locale.ROOT);
        if(!MODALITIES.contains(normalized))throw new IllegalArgumentException("Unknown modality; expected all, text, table, figure or ocr_page");
        return normalized;
    }
    private static String stringMetadata(Document document,String key){Object value=document.getMetadata().get(key);return value==null?"":String.valueOf(value);}
    private static int numberMetadata(Document document,String key){Object value=document.getMetadata().get(key);return value instanceof Number n?n.intValue():0;}
    private static String documentModality(Document document){String value=stringMetadata(document,"modality");return value.isBlank()?"text":value;}
    static boolean matchesModality(Document document,String filter){return "all".equals(filter)||filter.equals(documentModality(document));}
    private static Document snapshot(Document d){
        var builder=Document.builder().id(d.getId()).text(d.getText()).metadata(new HashMap<>(d.getMetadata()));
        if(d.getScore()!=null)builder.score(d.getScore());return builder.build();
    }
    public void upsertDocument(String docId,List<Document> documents){
        var staged=new LinkedHashMap<String,IndexedChunk>();
        for(var d:documents){if(!docId.equals(d.getMetadata().get("documentId")))throw new IllegalArgumentException("documentId mismatch");
            if(!d.getMetadata().containsKey("owner"))throw new IllegalArgumentException("owner required");
            var f=new HashMap<String,Integer>();var tokens=tokenize(d.getText());tokens.forEach(t->f.merge(t,1,Integer::sum));if(staged.put(d.getId(),new IndexedChunk(snapshot(d),Map.copyOf(f),tokens.size()))!=null)throw new IllegalArgumentException("Duplicate chunk id");}
        lock.writeLock().lock();try{
            for(String id:staged.keySet()){var previous=chunks.get(id);if(previous!=null&&!docId.equals(previous.document.getMetadata().get("documentId")))throw new IllegalArgumentException("Chunk id belongs to another document");}
            removeLocked(docId);chunks.putAll(staged);staged.forEach((id,c)->c.frequencies.keySet().forEach(t->inverted.computeIfAbsent(t,k->new HashSet<>()).add(id)));}finally{lock.writeLock().unlock();}
    }
    public void removeDocument(String docId){lock.writeLock().lock();try{removeLocked(docId);}finally{lock.writeLock().unlock();}}
    private void removeLocked(String docId){var ids=chunks.entrySet().stream().filter(e->docId.equals(e.getValue().document.getMetadata().get("documentId"))).map(Map.Entry::getKey).toList();
        for(String id:ids){var c=chunks.remove(id);for(String token:c.frequencies.keySet()){var posting=inverted.get(token);posting.remove(id);if(posting.isEmpty())inverted.remove(token);}}}
    private boolean visible(Document d,String owner){Object o=d.getMetadata().get("owner");return "public".equals(o)||(owner!=null&&owner.equals(o));}
    public List<SearchHit> search(String query,String owner,int topK,Mode mode,List<Document> denseCandidates){
        return search(query,owner,topK,mode,denseCandidates,"all");
    }
    public List<SearchHit> search(String query,String owner,int topK,Mode mode,List<Document> denseCandidates,String modalityFilter){
        String filter=normalizeModalityFilter(modalityFilter);
        if(query==null||query.isBlank()||topK<=0)return List.of();
        lock.readLock().lock();try{
            var bm=new HashMap<String,Double>();var docs=new LinkedHashMap<String,Document>();
            var visible=chunks.values().stream().filter(c->visible(c.document,owner)&&matchesModality(c.document,filter)).toList();
            double avg=visible.stream().mapToInt(IndexedChunk::length).average().orElse(1);int n=visible.size();
            if(mode!=Mode.DENSE_ONLY)for(String term:new HashSet<>(tokenize(query))){var posting=inverted.getOrDefault(term,Set.of());
                long df=posting.stream().filter(id->visible(chunks.get(id).document,owner)&&matchesModality(chunks.get(id).document,filter)).count();double idf=Math.log(1+(n-df+0.5)/(df+0.5));
                for(String id:posting){var c=chunks.get(id);if(!visible(c.document,owner)||!matchesModality(c.document,filter))continue;int tf=c.frequencies.get(term);double score=idf*tf*2.5/(tf+1.5*(0.25+0.75*c.length/Math.max(1,avg)));bm.merge(id,score,Double::sum);docs.put(id,c.document);}}
            var bmIds=bm.keySet().stream().sorted(Comparator.<String>comparingDouble(bm::get).reversed().thenComparing(s->s)).limit(12).toList();
            var dense=new LinkedHashMap<String,Double>();if(mode!=Mode.BM25_ONLY&&denseCandidates!=null)for(Document d:denseCandidates){if(!visible(d,owner)||!matchesModality(d,filter))continue;if(dense.size()>=12)break;dense.putIfAbsent(d.getId(),d.getScore()==null?0.0:d.getScore());docs.putIfAbsent(d.getId(),d);}
            var scores=new LinkedHashMap<String,Double>();int rank=0;for(String id:dense.keySet())scores.merge(id,1.0/(60+(++rank)),Double::sum);
            rank=0;for(String id:bmIds)scores.merge(id,1.0/(60+(++rank)),Double::sum);
            List<String> ids=new ArrayList<>(scores.keySet());
            List<Double> reranked=mode==Mode.HYBRID_RRF_RERANK?(remote==null?rerank(query,ids.stream().map(docs::get).toList()):remote.rerank(query,ids.stream().map(docs::get).toList())):Collections.nCopies(ids.size(),0.0);
            var hits=new ArrayList<SearchHit>();for(int i=0;i<ids.size();i++){String id=ids.get(i);Document d=docs.get(id);double r=reranked.get(i),rrf=scores.get(id);
                // Only explicit modality intent changes structured candidates; plain text scores are untouched.
                if(mode==Mode.HYBRID_RRF_RERANK&&r>0&&(("table".equals(documentModality(d))&&TABLE_INTENT.matcher(query).find())
                    ||("figure".equals(documentModality(d))&&FIGURE_INTENT.matcher(query).find())))r+=0.025*Math.min(1,r/0.15);
                double finalScore=switch(mode){case DENSE_ONLY->dense.getOrDefault(id,0.0);case BM25_ONLY->bm.getOrDefault(id,0.0);case HYBRID_RRF->rrf;case HYBRID_RRF_RERANK->rrf+r;};
                var meta=d.getMetadata();hits.add(new SearchHit(snapshot(d),finalScore,dense.getOrDefault(id,0.0),bm.getOrDefault(id,0.0),rrf,r,mode.name().toLowerCase(Locale.ROOT),id,String.valueOf(meta.getOrDefault("sectionHeading","")),((Number)meta.getOrDefault("offset",0)).intValue()));}
            return hits.stream().sorted(Comparator.comparingDouble(SearchHit::finalScore).reversed().thenComparing(h->h.document().getId())).limit(topK).toList();
        }finally{lock.readLock().unlock();}
    }
    public List<Double> rerank(String query,List<Document> candidates){
        String input=query==null?"":query;String[] terms=new HashSet<>(tokenize(input)).toArray(String[]::new);
        var identifiers=new HashSet<String>();var matcher=TOKENS.matcher(input);
        while(matcher.find()){String value=TRAILING_DOTS.matcher(matcher.group()).replaceAll("");
            if(value.indexOf('_')>=0||value.indexOf('/')>=0||value.indexOf('.')>=0||value.indexOf('-')>=0||CAMEL.matcher(value).find())identifiers.add(value.toLowerCase(Locale.ROOT));
        }
        LexicalFeatures[] prepared=new LexicalFeatures[candidates.size()];
        for(int i=0;i<prepared.length;i++)prepared[i]=features(candidates.get(i).getText());
        double[] weights=new double[terms.length];double total=0;
        for(int t=0;t<terms.length;t++){int df=0;for(var feature:prepared)if(feature.tokens.contains(terms[t]))df++;
            weights[t]=Math.log(1+(candidates.size()+0.5)/(df+0.5));total+=weights[t];
        }
        var result=new ArrayList<Double>(candidates.size());
        for(int i=0;i<candidates.size();i++){
            var feature=prepared[i];var heading=features(String.valueOf(candidates.get(i).getMetadata().getOrDefault("sectionHeading",""))).tokens;
            double covered=0;int titleMatches=0,exactMatches=0;
            for(int t=0;t<terms.length;t++){if(feature.tokens.contains(terms[t]))covered+=weights[t];if(heading.contains(terms[t]))titleMatches++;}
            for(String identifier:identifiers)if(feature.tokens.contains(identifier))exactMatches++;
            double coverage=covered/Math.max(1e-9,total),exact=exactMatches/(double)Math.max(1,identifiers.size()),title=titleMatches/(double)Math.max(1,terms.length);
            int span=minimumSpan(terms,feature);double proximity=span<0?0:coverage/(1+span/80.0);
            result.add(0.10*coverage+0.16*exact+0.035*title+0.035*proximity);
        }
        return result;
    }
}
