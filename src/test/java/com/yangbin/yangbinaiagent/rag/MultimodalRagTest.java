package com.yangbin.yangbinaiagent.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.itextpdf.io.image.ImageDataFactory;
import com.itextpdf.kernel.pdf.*;
import com.itextpdf.kernel.pdf.canvas.PdfCanvas;
import com.itextpdf.kernel.pdf.canvas.parser.PdfTextExtractor;
import com.itextpdf.kernel.font.PdfFontFactory;
import com.sun.net.httpserver.*;
import com.yangbin.yangbinaiagent.controller.KnowledgeController;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.work.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** MM-002: real loopback transport, generated PDF/images, mock embeddings; no external providers. */
class MultimodalRagTest {
    @TempDir Path root;
    final ObjectMapper json = new ObjectMapper();
    UserContext.Scope identity;
    @BeforeEach void identity() { identity = UserContext.open(UserContext.ADMIN); }
    @AfterEach void closeIdentity() { identity.close(); }

    @Test void disabledParserDoesNotConnectAndRejectsUnsafeEndpointPolicy() throws Exception {
        try (var server = new Stub(exchange -> respond(exchange, 200, valid(), "application/json"))) {
            assertThat(new MultimodalDocumentParser(json, "", 100, false).parse("scan.pdf", "application/pdf", pdf(true))).isEmpty();
            assertThat(new MultimodalDocumentParser(json, server.url(), 1000, false, false).parse("scan.pdf", "application/pdf", pdf(true))).isEmpty();
            assertThat(server.calls.get()).isZero();
            assertThat(parser(server).parse("x.pdf", "application/pdf", new byte[1024 * 1024 + 1])).isEmpty();
            assertThat(parser(server).parse("x.svg", "image/svg+xml", new byte[]{1})).isEmpty();
            assertThat(server.calls.get()).isZero();
        }
    }

    @Test void loopbackParserContractValidatesAndSanitizesPreview() throws Exception {
        try (var server = new Stub(exchange -> {
            try {
                assertThat(exchange.getRequestMethod()).isEqualTo("POST");
                var request = json.readTree(exchange.getRequestBody());
                assertThat(request.path("filename").asText()).isEqualTo("scan.pdf");
                assertThat(request.path("mime").asText()).isEqualTo("application/pdf");
                assertThat(Base64.getDecoder().decode(request.path("content_base64").asText())).startsWith("%PDF".getBytes());
                respond(exchange, 200, valid(), "application/json");
            } catch (IOException e) { throw new UncheckedIOException(e); }
        })) {
            var parsed = parser(server).parse("scan.pdf", "application/pdf", pdf(true)).orElseThrow();
            assertThat(parsed.pageCount()).isEqualTo(1);
            assertThat(parsed.blocks()).extracting(MultimodalDocumentParser.ParsedBlock::modality).containsExactly("table", "figure", "ocr_page");
            assertThat(ImageIO.read(new ByteArrayInputStream(parsed.assets().get("page1").bytes()))).isNotNull();
            assertThat(parsed.toString()).doesNotContain("98.5%", "iVBOR");
            byte[] bytes = parsed.assets().get("page1").bytes(); bytes[0] = 0;
            assertThat(parsed.assets().get("page1").bytes()[0]).isNotZero();
        }
    }

    @Test void rejectsInvalidSchemaDuplicateFieldsTrailingJsonAndInvalidImages() throws Exception {
        var mutations = List.<Consumer<ObjectNode>>of(
            n -> n.put("pageCount", "1"), n -> n.put("pageCount", 0), n -> n.put("pageCount", 101),
            n -> n.put("unexpected", true), n -> n.put("parseMode", "anything"),
            n -> ((ObjectNode)n.withArray("blocks").get(0)).put("modality", "script"),
            n -> ((ObjectNode)n.withArray("blocks").get(0)).put("pageNo", 2),
            n -> ((ObjectNode)n.withArray("blocks").get(0)).put("previewAssetId", "missing"),
            n -> ((ObjectNode)n.withArray("blocks").get(0)).put("blockId", "../outside"),
            n -> ((ObjectNode)n.withArray("blocks").get(0)).put("text", "x".repeat(60001)),
            n -> ((ObjectNode)n.path("assets").path("page1")).put("mime", "image/svg+xml"),
            n -> ((ObjectNode)n.path("assets").path("page1")).put("content_base64", "AAECAw=="),
            n -> n.withArray("blocks").add(n.withArray("blocks").get(0).deepCopy())
        );
        for (var mutation : mutations) {
            ObjectNode body = (ObjectNode)json.readTree(valid()); mutation.accept(body);
            try (var server = new Stub(e -> respond(e, 200, body.toString(), "application/json"))) {
                assertThat(parser(server).parse("x.pdf", "application/pdf", pdf(true))).as(body.fieldNames().toString()).isEmpty();
            }
        }
        for (String body : List.of(valid() + " {}", valid().replace("\"pageCount\":1", "\"pageCount\":1,\"pageCount\":1"), "[]")) {
            try (var server = new Stub(e -> respond(e, 200, body, "application/json"))) {
                assertThat(parser(server).parse("x.pdf", "application/pdf", pdf(true))).isEmpty();
            }
        }
    }

    @Test void noRedirectRetryOrOversizedResponseAndTotalBodyTimeout() throws Exception {
        try (var redirect = new Stub(e -> { e.getResponseHeaders().set("Location", "/parse"); respond(e, 302, "{}", "application/json"); })) {
            assertThat(parser(redirect).parse("x.pdf", "application/pdf", pdf(true))).isEmpty();
            assertThat(redirect.calls.get()).isEqualTo(1);
        }
        for (int status : List.of(429, 500, 503)) try (var server = new Stub(e -> respond(e, status, "{}", "application/json"))) {
            assertThat(parser(server).parse("x.pdf", "application/pdf", pdf(true))).isEmpty(); assertThat(server.calls.get()).isEqualTo(1);
        }
        try (var server = new Stub(e -> respond(e, 200, " ".repeat(MultimodalDocumentParser.MAX_RESPONSE_BYTES + 1), "application/json"))) {
            assertThat(parser(server).parse("x.pdf", "application/pdf", pdf(true))).isEmpty();
        }
        try (var server = new Stub(e -> {
            try { e.getResponseHeaders().set("Content-Type", "application/json");e.sendResponseHeaders(200, 0);e.getResponseBody().write('{');e.getResponseBody().flush();Thread.sleep(1200);e.close(); }
            catch (Exception ignored) { e.close(); }
        })) {
            long start = System.nanoTime();
            assertThat(new MultimodalDocumentParser(json, server.url(), 200, false).parse("x.pdf", "application/pdf", pdf(true))).isEmpty();
            assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(1100);
        }
    }

    @Test void scannedPdfIngestsStructuredBlocksAndRoundTripsOldAndNewJson() throws Exception {
        try (var server = new Stub(e -> respond(e, 200, valid(), "application/json"))) {
            var store = mock(VectorStore.class); var engine = new HybridRetrievalEngine();
            var manager = manager(store, engine, parser(server), disabledOcr());
            var entry = manager.upload(upload("scan.pdf", "application/pdf", pdf(true)));
            assertThat(entry.parseMode()).isEqualTo("multimodal_sidecar");
            assertThat(entry.pageCount()).isEqualTo(1); assertThat(entry.tableCount()).isEqualTo(1);assertThat(entry.figureCount()).isEqualTo(1);
            assertThat(entry.blocks()).hasSize(3);assertThat(manager.list().getFirst().blocks()).isEmpty();
            var restarted = manager(store, engine, parser(server), disabledOcr());
            assertThat(restarted.detail(entry.id()).blocks()).isEqualTo(entry.blocks());
            assertThat(restarted.asset(entry.id(), "page1").mime()).isEqualTo("image/png");
            restarted.delete(entry.id());
            assertThat(Files.list(root).toList()).isEmpty();
        }
        var old = json.readValue("{\"id\":\"old\",\"filename\":\"a.txt\",\"text\":\"legacy\",\"state\":\"READY\",\"chunks\":1,\"builtin\":false,\"error\":\"\",\"futureField\":true}", KnowledgeDocuments.Entry.class);
        assertThat(old.owner()).isEqualTo("admin");assertThat(old.blocks()).isEmpty();assertThat(old.parseMode()).isNull();
        assertThat(new KnowledgeDocuments.Entry("id","a","text","READY",1,false,"","admin").blocks()).isEmpty();
    }

    @Test void normalPdfKeepsItextAndFailedSidecarFallsBackWithoutLosingText() throws Exception {
        try (var server = new Stub(e -> respond(e, 503, "{}", "application/json"))) {
            var manager = manager(mock(VectorStore.class),new HybridRetrievalEngine(),parser(server),disabledOcr());
            var regular = manager.upload(upload("normal.pdf", "application/pdf", pdf(false)));
            assertThat(regular.parseMode()).isEqualTo("itext");assertThat(regular.text()).contains("reliable");assertThat(server.calls.get()).isZero();
            var fallbackManager = manager(mock(VectorStore.class),new HybridRetrievalEngine(),new MultimodalDocumentParser(json, server.url(), 1000, true),disabledOcr());
            var fallback = fallbackManager.upload(upload("fallback.pdf", "application/pdf", pdf(false)));
            assertThat(fallback.parseMode()).isEqualTo("itext_fallback");assertThat(fallback.pageCount()).isEqualTo(1);assertThat(fallback.text()).contains("reliable");
            assertThatThrownBy(() -> fallbackManager.upload(upload("scan.pdf", "application/pdf", pdf(true)))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("扫描 PDF");
        }
    }

    @Test void imageDocumentUsesParserAndOriginalPreviewOrRealOcrFallback() throws Exception {
        try (var server = new Stub(e -> respond(e, 200, valid(), "application/json"))) {
            var docs = manager(mock(VectorStore.class),new HybridRetrievalEngine(),parser(server),disabledOcr());
            var entry = docs.upload(upload("table.png", "image/png", png()));
            assertThat(entry.parseMode()).isEqualTo("multimodal_sidecar");
            assertThat(Files.exists(root.resolve("assets/admin/" + entry.id() + "/original.bin"))).isTrue();
        }
        try (var server = new Stub(e -> respond(e, 200, "{\"text\":\"Scanned invoice total 42.3 ms\"}", "application/json"))) {
            var docs = manager(mock(VectorStore.class),new HybridRetrievalEngine(),disabledParser(),new VisionFallbackClient(json,server.url(),1000));
            var entry = docs.upload(upload("scan.jpg", "image/jpeg", jpeg()));
            assertThat(entry.parseMode()).isEqualTo("ocr_fallback");assertThat(entry.blocks().getFirst().modality()).isEqualTo("ocr_page");
            assertThat(docs.asset(entry.id(),entry.blocks().getFirst().previewAssetId()).mime()).isEqualTo("image/jpeg");
        }
        var disabled = manager(mock(VectorStore.class),new HybridRetrievalEngine(),disabledParser(),disabledOcr());
        assertThatThrownBy(() -> disabled.upload(upload("scan.png", "image/png", png()))).hasMessageContaining("OCR");
        assertThatThrownBy(() -> disabled.upload(upload("scan.pdf", "application/pdf", pdf(true)))).hasMessageContaining("扫描 PDF");
        assertThatThrownBy(() -> disabled.upload(upload("fake.jpg", "image/jpeg", png()))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> disabled.upload(upload("huge.png", "image/png", new byte[5*1024*1024+1]))).hasMessageContaining("5 MB");
    }

    @Test void atomicTableAndFigureChunksAndNumericCitationRejection() {
        var blocks = List.of(new MultimodalDocumentParser.ParsedBlock("tab", "table", 3, "results", "Table 1", "Metric | value\naccuracy | 98.5%\n".repeat(100), "page3"),
                new MultimodalDocumentParser.ParsedBlock("fig", "figure", 4, "latency", "Figure 2", "Latency 42.3 ms; revenue $1.2M", "page4"));
        var chunks = new HybridRetrievalEngine().chunkStructuredDocument("doc", "paper.pdf", blocks,"admin");
        assertThat(chunks).hasSize(2);assertThat(chunks.getFirst().getText()).contains("accuracy | 98.5%\n".repeat(1));
        assertThat(chunks.getFirst().getMetadata()).containsEntry("modality", "table").containsEntry("pageNo",3).containsEntry("previewAssetId","page3");
        var verifier = new CitationVerifier();
        var evidence = List.of(new CitationVerifier.EvidenceChunk("1","paper.pdf","系统准确率达到 98.5%，延迟为 42.3 ms。","table",3));
        assertThat(verifier.verify("系统准确率达到 99.5%。[资料1]",evidence).ungroundedSentences()).isNotEmpty();
        assertThat(verifier.verify("系统准确率达到 98.5%。[资料1]",evidence).ungroundedSentences()).isEmpty();
    }

    @Test void assetEndpointHidesOtherOwnersMissingAndTraversalAndSetsSecurityHeaders() throws Exception {
        try (var server = new Stub(e -> respond(e, 200, valid(), "application/json"))) {
            var docs = manager(mock(VectorStore.class),new HybridRetrievalEngine(),parser(server),disabledOcr());
            var entry = docs.upload(upload("scan.pdf", "application/pdf", pdf(true)));
            @SuppressWarnings("unchecked") ObjectProvider<KnowledgeDocuments> provider = mock(ObjectProvider.class);
            @SuppressWarnings("unchecked") ObjectProvider<KnowledgeService> knowledge = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(docs);
            var controller = new KnowledgeController(provider, knowledge);
            var mvc = MockMvcBuilders.standaloneSetup(controller).build();
            mvc.perform(get("/ai/knowledge/{id}/assets/page1",entry.id())).andExpect(status().isOk())
                    .andExpect(content().contentType("image/png")).andExpect(header().string("X-Content-Type-Options","nosniff"))
                    .andExpect(header().string("Cache-Control","no-store"));
            mvc.perform(get("/ai/knowledge/{id}/assets/missing",entry.id())).andExpect(status().isNotFound());
            assertThat(controller.asset(entry.id(), "../page1").getStatusCode().value()).isEqualTo(404);
            try (var other = UserContext.open(new UserContext.User("b".repeat(32),"user"))) {
                mvc.perform(get("/ai/knowledge/{id}/assets/page1",entry.id())).andExpect(status().isNotFound());
                assertThat(docs.list()).isEmpty();
            }
            Files.write(root.resolve("assets/admin/" + entry.id() + "/page1.bin"), new byte[]{1,2,3});
            mvc.perform(get("/ai/knowledge/{id}/assets/page1",entry.id())).andExpect(status().isNotFound());
        }
    }

    @Test void failedIndexingCleansPreviewBytesMetadataAndDocument() throws Exception {
        try (var server = new Stub(e -> respond(e, 200, valid(), "application/json"))) {
            var store = mock(VectorStore.class);doThrow(new IllegalStateException("offline embedding failure")).when(store).add(anyList());
            var docs = manager(store,new HybridRetrievalEngine(),parser(server),disabledOcr());
            assertThatThrownBy(() -> docs.upload(upload("scan.pdf","application/pdf",pdf(true)))).isInstanceOf(IllegalStateException.class);
            assertThat(docs.list()).isEmpty();assertThat(Files.list(root).toList()).isEmpty();
        }
    }

    KnowledgeDocuments manager(VectorStore store, HybridRetrievalEngine engine, MultimodalDocumentParser parser, VisionFallbackClient ocr) throws Exception {
        var loader=mock(LoveAppDocumentLoader.class);when(loader.loadMarkdowns()).thenReturn(List.of());
        return new KnowledgeDocuments(store,loader,json,root.toString(),engine,parser,ocr);
    }
    MultimodalDocumentParser parser(Stub server) { return new MultimodalDocumentParser(json,server.url(),2000,false); }
    MultimodalDocumentParser disabledParser() { return new MultimodalDocumentParser(json,"",1000,false); }
    VisionFallbackClient disabledOcr() { return new VisionFallbackClient(json,"",1000); }
    MockMultipartFile upload(String name,String mime,byte[] bytes) { return new MockMultipartFile("file",name,mime,bytes); }
    byte[] png() { return image("png"); }
    byte[] jpeg() { return image("jpeg"); }
    byte[] image(String format) {
        try { var output=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(48,32,BufferedImage.TYPE_INT_RGB),format,output);return output.toByteArray(); }
        catch(IOException e){throw new UncheckedIOException(e);}
    }
    byte[] pdf(boolean scan) throws IOException {
        var output=new ByteArrayOutputStream();
        try(var pdf=new PdfDocument(new PdfWriter(output))) {
            var canvas=new PdfCanvas(pdf.addNewPage());
            if(scan)canvas.addImageAt(ImageDataFactory.create(png()),20,20,false);
            else canvas.beginText().setFontAndSize(PdfFontFactory.createFont(),12).moveText(20,700)
                    .showText("This is reliable textual evidence about document parsing with more than forty characters.").endText();
        }
        return output.toByteArray();
    }
    String valid() {
        try {
            var blocks=List.of(new MultimodalDocumentParser.ParsedBlock("table1","table",1,"Results","Accuracy table","accuracy | 98.5%","page1"),
                    new MultimodalDocumentParser.ParsedBlock("figure1","figure",1,"Results","Latency plot","latency | 42.3 ms","page1"),
                    new MultimodalDocumentParser.ParsedBlock("scan1","ocr_page",1,"","","scanned invoice total $1.2M","page1"));
            return json.writeValueAsString(Map.of("parseMode","multimodal_sidecar","pageCount",1,"blocks",blocks,
                    "assets",Map.of("page1",Map.of("assetId","page1","mime","image/png","content_base64",Base64.getEncoder().encodeToString(png())))));
        } catch(IOException e){throw new UncheckedIOException(e);}
    }
    void respond(HttpExchange e,int status,String text,String mime) {
        try { byte[] body=text.getBytes(StandardCharsets.UTF_8);e.getResponseHeaders().set("Content-Type",mime);e.sendResponseHeaders(status,body.length);e.getResponseBody().write(body); }
        catch(IOException ignored) { } finally { e.close(); }
    }
    static final class Stub implements AutoCloseable {
        final HttpServer server;final ExecutorService executor=Executors.newVirtualThreadPerTaskExecutor();final AtomicInteger calls=new AtomicInteger();
        Stub(Consumer<HttpExchange> handler)throws IOException {server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(executor);server.createContext("/parse",e->{calls.incrementAndGet();handler.accept(e);});server.start();}
        String url(){return "http://127.0.0.1:"+server.getAddress().getPort()+"/parse";}
        public void close(){server.stop(0);executor.shutdownNow();}
    }
}
