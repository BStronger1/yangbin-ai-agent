package com.yangbin.yangbinaiagent.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import static com.yangbin.yangbinaiagent.rag.OfficeAndRepoIngestParser.*;
import com.yangbin.yangbinaiagent.work.VisionFallbackClient;
import com.yangbin.yangbinaiagent.work.VisionImageProcessor;
import com.itextpdf.kernel.pdf.*;
import com.itextpdf.kernel.pdf.canvas.parser.PdfTextExtractor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
@ConditionalOnProperty(name="app.rag.enabled",havingValue="true")
public class KnowledgeDocuments {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Entry(String id,String filename,String text,String state,int chunks,boolean builtin,String error,String owner,
                        String parseMode,int pageCount,int tableCount,int figureCount,List<MultimodalDocumentParser.ParsedBlock> blocks) {
        public Entry {if(owner==null)owner=builtin?"public":"admin";blocks=blocks==null?List.of():List.copyOf(blocks);}
        public Entry(String id,String filename,String text,String state,int chunks,boolean builtin,String error,String owner) {
            this(id,filename,text,state,chunks,builtin,error,owner,null,0,0,0,List.of());
        }
    }
    private final Map<String,Entry> entries=new ConcurrentHashMap<>();
    private final VectorStore store;
    private final Path root;
    private final ObjectMapper json;
    private final HybridRetrievalEngine engine;
    private final MultimodalDocumentParser parser;
    private final VisionFallbackClient ocr;
    private final KnowledgeAssets assets;
    private AgentEventBus events;
    @Autowired void setEventBus(AgentEventBus events) { this.events = events; }
    public KnowledgeDocuments(@Qualifier("loveAppVectorStore") VectorStore store, LoveAppDocumentLoader loader,
            ObjectMapper json,@Value("${app.rag.upload-dir:tmp/knowledge}") String directory) throws IOException {
        this(store,loader,json,directory,new HybridRetrievalEngine());
    }
    public KnowledgeDocuments(@Qualifier("loveAppVectorStore") VectorStore store, LoveAppDocumentLoader loader,
            ObjectMapper json,@Value("${app.rag.upload-dir:tmp/knowledge}") String directory, HybridRetrievalEngine engine) throws IOException {
        this(store,loader,json,directory,engine,new MultimodalDocumentParser(json,"",15000,false),new VisionFallbackClient(json,"",8000));
    }
    @Autowired
    public KnowledgeDocuments(@Qualifier("loveAppVectorStore") VectorStore store, LoveAppDocumentLoader loader,
            ObjectMapper json,@Value("${app.rag.upload-dir:tmp/knowledge}") String directory, HybridRetrievalEngine engine,
            MultimodalDocumentParser parser, VisionFallbackClient ocr) throws IOException {
        this.store=store;this.json=json;this.engine=engine;this.parser=parser;this.ocr=ocr;this.root=Path.of(directory).toAbsolutePath().normalize();
        KnowledgeAssets.checked(root);Files.createDirectories(root);KnowledgeAssets.checked(root);this.assets=new KnowledgeAssets(root,json);
        var groups=new TreeMap<String,StringBuilder>();
        for(var doc:loader.loadMarkdowns()) groups.computeIfAbsent(doc.getMetadata().get("filename").toString(),k->new StringBuilder()).append(doc.getText()).append("\n");
        groups.forEach((name,text)->{String id="builtin-"+name;var docs=engine.chunkDocument(id,name,text.toString(),"public");
            entries.put(id,new Entry(id,name,text.toString(),"READY",docs.size(),true,"","public"));engine.upsertDocument(id,docs);});
        try(var files=Files.list(root)) {
            for(Path file:files.filter(p->p.getFileName().toString().matches("(?:blog-)?[a-f0-9-]{36}\\.json")).toList()) {
                KnowledgeAssets.checked(file);
                Entry e=json.readValue(file.toFile(),Entry.class);
                if(!file.getFileName().toString().equals(e.id()+".json")||!UserContext.validId(e.owner()))throw new IOException("知识库记录标识无效");
                try { index(e); } catch(Exception ex) { synchronized(store){try{store.delete(chunkIds(e));}catch(Exception cleanup){if(cleanup!=ex)ex.addSuppressed(cleanup);}engine.removeDocument(e.id());}cleanupAssets(e,ex);entries.put(e.id(),state(e,"FAILED",0,"索引失败，请重试")); }
            }
        }
    }
    public List<Entry> list(){return entries.values().stream().filter(this::visible).sorted(Comparator.comparing(Entry::filename)).map(KnowledgeDocuments::summary).toList();}
    private static Entry summary(Entry e){return new Entry(e.id(),e.filename(),"",e.state(),e.chunks(),e.builtin(),e.error(),e.owner(),e.parseMode(),e.pageCount(),e.tableCount(),e.figureCount(),List.of());}
    private boolean visible(Entry e){return e.builtin()||e.owner().equals(UserContext.current().id());}
    public Entry detail(String id){var e=entries.get(id);if(e==null||!visible(e))throw new IllegalArgumentException("文档不存在");return e;}
    public synchronized Entry upload(MultipartFile file) throws IOException {
        String owner = UserContext.current().id();
        long started = System.nanoTime();
        checkQuota();
        String name = file.getOriginalFilename();
        if (!safeName(name, false)) throw new IllegalArgumentException("无效文件名");
        String ext = extension(name), mimeType = media(file.getContentType());
        byte[] bytes = read(file);
        String text, parseMode="text";
        if (!supports(name) && !TranscriptMediaIngestParser.supports(name)
                && !Set.of("md", "txt").contains(ext) && !matchesBinary(name, mimeType, bytes))
            throw new IllegalArgumentException("不支持的文档或文件内容与 MIME 不符");
        int pageCount=0;
        List<MultimodalDocumentParser.ParsedBlock> blocks=List.of();
        Map<String,MultimodalDocumentParser.PreviewAsset> previews=new LinkedHashMap<>();
        if (TranscriptMediaIngestParser.supports(name)) {
            String transcriptRaw = plain(ext, mimeType, bytes);
            var parsed = TranscriptMediaIngestParser.parse(name, transcriptRaw);
            blocks = parsed.blocks();
            pageCount = parsed.pageCount();
            parseMode = parsed.parseMode();
            text = structuredText(blocks);
        } else if (supports(name)) {
            var parsed = parser.parse(name, mimeType, bytes).orElseThrow();
            blocks = parsed.blocks();
            pageCount = parsed.pageCount();
            parseMode = parsed.parseMode();
            text = structuredText(blocks);
        } else if(ext.equals("pdf")) {
            var out=new StringBuilder();int lowDensityPages=0;
            try(var pdf=new PdfDocument(new PdfReader(new ByteArrayInputStream(bytes)))) {
                pageCount=pdf.getNumberOfPages();
                if(pageCount<1||pageCount>100)throw new IllegalArgumentException("PDF 最多 100 页");
                for(int i=1;i<=pdf.getNumberOfPages();i++) {
                    String pageText=PdfTextExtractor.getTextFromPage(pdf.getPage(i));
                    if(pageText.replaceAll("\\s+","").length()<40)lowDensityPages++;
                    out.append(pageText).append("\n");
                    if(out.length()>60000)throw new IllegalArgumentException("解析后文本最多 60000 字符");
                }
            } catch (com.itextpdf.kernel.exceptions.PdfException | com.itextpdf.io.exceptions.IOException | IOException malformed) {
                throw new IllegalArgumentException("PDF 内容无效或已加密");
            }
            text=out.toString();parseMode="itext";
            if(parser.enabled()&&(lowDensityPages>0||parser.parseAllPdf())) {
                var parsed=parser.parse(name,"application/pdf",bytes);
                if(parsed.isPresent()) {
                    var result=parsed.get();blocks=result.blocks();previews.putAll(result.assets());pageCount=result.pageCount();
                    text=structuredText(blocks);parseMode="multimodal_sidecar";
                } else parseMode="itext_fallback";
            }
            if(text.isBlank())throw new IllegalArgumentException("扫描 PDF 没有可索引文本；请启用多模态解析边车并确认解析成功");
        } else if(mimeType.startsWith("image/")) {
            var prepared=new VisionImageProcessor().prepare(bytes,name,mimeType);
            String preparedName = mimeType.equals(prepared.mime()) ? name : name.substring(0, name.lastIndexOf('.')) + ".jpg";
            var parsed=parser.enabled()?parser.parse(preparedName,prepared.mime(),prepared.bytes()):Optional.<MultimodalDocumentParser.ParsedDocument>empty();
            if(parsed.isPresent()) {
                var result=parsed.get();blocks=result.blocks();previews.putAll(result.assets());pageCount=result.pageCount();parseMode="multimodal_sidecar";
            } else {
                var extracted=ocr.extractText(prepared);
                if(extracted.isEmpty())throw new IllegalArgumentException("图片没有可索引文本；请启用多模态解析或 OCR 边车并确认解析成功");
                blocks=List.of(new MultimodalDocumentParser.ParsedBlock("ocr-1","ocr_page",1,"","",extracted.get(),""));
                pageCount=1;parseMode="ocr_fallback";
            }
            String previewId="original";while(previews.containsKey(previewId))previewId+="_";
            previews.put(previewId,new MultimodalDocumentParser.PreviewAsset(previewId,prepared.mime(),prepared.bytes()));
            String imageId=previewId;
            blocks=blocks.stream().map(b->b.previewAssetId().isBlank()?new MultimodalDocumentParser.ParsedBlock(b.blockId(),b.modality(),b.pageNo(),b.sectionHeading(),b.caption(),b.text(),imageId):b).toList();
            text=structuredText(blocks);
        } else {
            text = plain(ext, mimeType, bytes);
        }
        Entry result = persist(owner, name, text, parseMode, pageCount, blocks, previews);
        publish(result, switch (ext) { case "jpeg" -> "jpg"; case "htm" -> "html"; default -> ext; }, started);
        return result;
    }

    public record BatchResult(List<Entry> documents, int skipped) {}

    public synchronized BatchResult uploadBatch(List<MultipartFile> files) throws IOException {
        String owner = UserContext.current().id();
        long started = System.nanoTime();
        if (files == null || files.isEmpty() || files.size() > 30) throw new IllegalArgumentException("每批须为 1 至 30 个文件");
        long total = 0;
        for (var file : files) {
            if (file.getSize() < 0 || file.getSize() > MAX_BYTES - total) throw new IllegalArgumentException("每批最多 5 MB");
            total += file.getSize(); // excluded parts count too
        }
        List<Source> sources = new ArrayList<>();
        for (var file : files) if (!file.isEmpty()) source(file).ifPresent(sources::add);
        if (sources.isEmpty()) throw new IllegalArgumentException("没有可入库的代码或文本文件");
        if (entries.values().stream().filter(e -> !e.builtin() && visible(e)).count() + sources.size() > 100)
            throw new IllegalArgumentException("最多保存 100 个上传文档");
        var saved = new ArrayList<Entry>();
        try {
            for (var item : sources) saved.add(persist(owner, item.name(), item.text(), item.format().equals("code") ? "code" : "text",
                    0, List.of(), Map.of()));
        } catch (RuntimeException failure) {
            for (var entry : saved) {
                try { delete(entry.id()); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
        for (int i=0; i<saved.size(); i++) publish(saved.get(i), sources.get(i).format(), started);
        return new BatchResult(saved.stream().map(KnowledgeDocuments::summary).toList(), files.size()-saved.size());
    }

    private void publish(Entry entry, String format, long started) {
        if (events == null) return;
        events.publish(new AgentRuntimeEvent(null, null, null, entry.owner(), AgentRuntimeEvent.Workspace.SYSTEM,
                AgentRuntimeEvent.Stage.EXECUTION, AgentRuntimeEvent.EventType.KNOWLEDGE_INGESTED,
                AgentRuntimeEvent.Status.SUCCEEDED, System.currentTimeMillis(), Map.of("format", format,
                "chunkCount", entry.chunks(), "tableCount", entry.tableCount(), "durationMs", (System.nanoTime()-started)/1_000_000)));
    }

    private Entry persist(String owner, String name, String text, String parseMode, int pageCount,
                          List<MultimodalDocumentParser.ParsedBlock> blocks, Map<String, MultimodalDocumentParser.PreviewAsset> previews) {
        if (text.isBlank() || text.indexOf('\0') >= 0 || (!blocks.isEmpty() && text.length() > MAX_TEXT)
                || text.lines().limit(100_001).count() > 100_000) throw new IllegalArgumentException("文档无有效文本或超过索引预算");
        Entry e=new Entry(UUID.randomUUID().toString(),name,text,"INDEXING",0,false,"",owner,parseMode,pageCount,
                (int)blocks.stream().filter(b->b.modality().equals("table")).count(),(int)blocks.stream().filter(b->b.modality().equals("figure")).count(),blocks);
        entries.put(e.id(),e);
        synchronized(store){
            try {assets.save(e.owner(),e.id(),previews);index(e);save(entries.get(e.id()));return detail(e.id());}
            catch(Exception ex){try{store.delete(chunkIds(e));}catch(Exception cleanup){if(cleanup!=ex)ex.addSuppressed(cleanup);}engine.removeDocument(e.id());entries.remove(e.id());try{assets.delete(e.owner(),e.id());Files.deleteIfExists(root.resolve(e.id()+".json"));}catch(Exception cleanup){ex.addSuppressed(cleanup);}throw new IllegalStateException("文档索引失败，未保存，请稍后重试",ex);}
        }
    }
    private static String structuredText(List<MultimodalDocumentParser.ParsedBlock> blocks) {
        return blocks.stream().map(b->String.join("\n",b.sectionHeading(),b.caption(),b.text()).strip()).collect(java.util.stream.Collectors.joining("\n\n"));
    }
    private static Entry state(Entry e,String state,int chunks,String error) {
        return new Entry(e.id(),e.filename(),e.text(),state,chunks,e.builtin(),error,e.owner(),e.parseMode(),e.pageCount(),e.tableCount(),e.figureCount(),e.blocks());
    }
    private void cleanupAssets(Entry e,Exception failure) {
        try{assets.delete(e.owner(),e.id());}catch(Exception cleanup){if(cleanup!=failure)failure.addSuppressed(cleanup);}
    }
    public MultimodalDocumentParser.PreviewAsset asset(String id,String assetId)throws IOException {
        Entry e=detail(id);
        if(!MultimodalDocumentParser.validAssetId(assetId)||e.blocks().stream().noneMatch(b->assetId.equals(b.previewAssetId())))throw new FileNotFoundException("预览资源不存在");
        return assets.read(e.owner(),e.id(),assetId);
    }
    private void checkQuota() {
        if(entries.values().stream().filter(e->!e.builtin()&&visible(e)).count()>=100)throw new IllegalArgumentException("最多保存 100 个上传文档");
    }

    /** Stable owner-scoped document ID. Stage new chunks under separate IDs so failed embeddings preserve the prior article. */
    public synchronized Entry importBlog(String postId, String title, String markdown) throws IOException {
        String owner = UserContext.current().id();
        String id = "blog-" + UUID.nameUUIDFromBytes((owner + "/" + postId).getBytes(StandardCharsets.UTF_8));
        String filename = title.replace('/', '／').replace('\\', '＼') + ".md";
        Entry before = entries.get(id);
        if (before == null) checkQuota();
        if (before != null && before.state().equals("READY") && before.filename().equals(filename) && before.text().equals(markdown)) return before;
        Entry input = new Entry(id, filename, markdown, "INDEXING", 0, false, "", owner);
        var staged = indexedChunks(input);
        Entry ready = new Entry(id, filename, markdown, "READY", staged.size(), false, "", owner);
        synchronized (store) {
            try {
                store.add(staged);
                save(ready);
                if (before != null && (!before.filename().equals(filename) || !before.text().equals(markdown))) store.delete(chunkIds(before));
                engine.upsertDocument(id,staged);
                entries.put(id,ready);
            } catch (Exception failure) {
                try{store.delete(staged.stream().map(Document::getId).toList());}catch(Exception cleanup){if(cleanup!=failure)failure.addSuppressed(cleanup);}
                if(before!=null){try{store.add(indexedChunks(before));}catch(Exception restore){if(restore!=failure)failure.addSuppressed(restore);}try{save(before);}catch(Exception restore){if(restore!=failure)failure.addSuppressed(restore);}engine.upsertDocument(id,indexedChunks(before));}
                else {engine.removeDocument(id);Files.deleteIfExists(root.resolve(id+".json"));}
                throw new IOException("文章索引未完成，请稍后重试", failure);
            }
        }
        return ready;
    }

    private List<Document> indexedChunks(Entry e) {
        String version = e.id().startsWith("blog-")
                ? "-" + UUID.nameUUIDFromBytes((e.filename() + "\0" + e.text()).getBytes(StandardCharsets.UTF_8))
                : "";
        var chunks=e.blocks().isEmpty()?engine.chunkDocument(e.id(),e.filename(),e.text(),e.owner()):engine.chunkStructuredDocument(e.id(),e.filename(),e.blocks(),e.owner());
        return chunks.stream().map(d -> {
            var metadata = new HashMap<>(d.getMetadata());
            metadata.put("owner",e.owner());
            return new Document(d.getId() + version,d.getText(),metadata);
        }).toList();
    }
    private List<String> chunkIds(Entry e){return indexedChunks(e).stream().map(Document::getId).toList();}
    private void index(Entry e){
        var docs=indexedChunks(e);
        entries.put(e.id(),state(e,"INDEXING",docs.size(),""));
        synchronized(store){store.add(docs);engine.upsertDocument(e.id(),docs);}
        entries.put(e.id(),state(e,"READY",docs.size(),""));
    }
    private void save(Entry e)throws IOException{
        KnowledgeAssets.checked(root);KnowledgeAssets.checked(root.resolve(e.id()+".json"));
        Path temp=Files.createTempFile(root,"upload-",".tmp");
        try {json.writeValue(temp.toFile(),e);Files.move(temp,root.resolve(e.id()+".json"),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}finally{Files.deleteIfExists(temp);}
    }
    public synchronized void delete(String id)throws IOException{
        Entry e=detail(id);if(e.builtin())throw new IllegalArgumentException("内置文档不可删除");
        synchronized(store){
            try{store.delete(chunkIds(e));assets.delete(e.owner(),e.id());Files.deleteIfExists(root.resolve(e.id()+".json"));}
            catch(Exception failure){try{store.add(indexedChunks(e));}catch(Exception restore){if(restore!=failure)failure.addSuppressed(restore);}throw new IOException("删除索引失败",failure);}
            engine.removeDocument(id);entries.remove(id);
        }
    }
    public synchronized Entry reindex(String id)throws IOException{
        Entry e=detail(id);if(e.builtin())throw new IllegalArgumentException("内置文档随应用启动建立索引");
        synchronized(store){try {index(e);save(detail(id));return detail(id);}catch(Exception ex){
            if("READY".equals(e.state())){try{store.add(indexedChunks(e));}catch(Exception restore){if(restore!=ex)ex.addSuppressed(restore);}engine.upsertDocument(id,indexedChunks(e));entries.put(id,e);}
            else{try{store.delete(chunkIds(e));}catch(Exception cleanup){if(cleanup!=ex)ex.addSuppressed(cleanup);}cleanupAssets(e,ex);engine.removeDocument(id);entries.put(id,state(e,"FAILED",0,"索引失败，请重试"));}
            throw new IllegalStateException("索引失败",ex);
        }}
    }
}
