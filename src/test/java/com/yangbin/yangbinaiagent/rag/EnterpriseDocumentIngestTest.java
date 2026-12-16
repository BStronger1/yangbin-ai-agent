package com.yangbin.yangbinaiagent.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.config.InternalApiTokenFilter;
import com.yangbin.yangbinaiagent.controller.KnowledgeController;
import com.yangbin.yangbinaiagent.controller.WorkspaceErrors;
import com.yangbin.yangbinaiagent.runtime.AgentEventBus;
import com.yangbin.yangbinaiagent.runtime.AgentRuntimeEvent;
import com.yangbin.yangbinaiagent.security.UserContext;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Offline: generated Office packages, in-process MVC and a mock embedding store. */
class EnterpriseDocumentIngestTest {
    private static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String BATCH = "/api/ai/knowledge/ingest/batch";
    private static final int LIMIT = 5 * 1024 * 1024;
    private static final UserContext.User A = new UserContext.User("a".repeat(32), "user");
    private static final UserContext.User B = new UserContext.User("b".repeat(32), "user");
    private static final String[][] GRID = {{"Model", "Accuracy", "Recall"}, {"Alpha", "96.88%", "89.50%"}, {"Beta", "93.75%", "87.25%"}};
    private final ObjectMapper json = new ObjectMapper();
    private final MultimodalDocumentParser parser = new MultimodalDocumentParser(json, "", 100, false);
    private final AgentEventBus bus = new AgentEventBus();
    private final VectorStore store = mock(VectorStore.class);
    private final HybridRetrievalEngine engine = new HybridRetrievalEngine();
    @TempDir Path dir;

    private KnowledgeDocuments docs() throws IOException {
        var loader = mock(LoveAppDocumentLoader.class);
        when(loader.loadMarkdowns()).thenReturn(List.of());
        var docs = new KnowledgeDocuments(store, loader, json, dir.toString(), engine);
        docs.setEventBus(bus);
        return docs;
    }

    private static MockMultipartFile file(String name, String mime, byte[] bytes) {
        return new MockMultipartFile("files", name, mime, bytes);
    }
    private static MockMultipartFile source(String name) {
        return file(name, "text/plain", "privateFixtureText".getBytes(UTF_8));
    }
    private static byte[] word() throws IOException {
        try (var doc = new XWPFDocument(); var out = new ByteArrayOutputStream()) {
            var title = doc.createParagraph(); title.setStyle("Heading1"); title.createRun().setText("Metrics");
            var sub = doc.createParagraph(); sub.setStyle("Heading2"); sub.createRun().setText("Results");
            doc.createParagraph().createRun().setText("Before");
            var table = doc.createTable(3,3);
            for (int i=0; i<3; i++) for (int j=0; j<3; j++) table.getRow(i).getCell(j).setText(GRID[i][j]);
            doc.createParagraph().createRun().setText("After");
            doc.write(out);
            return out.toByteArray();
        }
    }
    private static byte[] excel() throws IOException {
        try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var sheet = book.createSheet("Metrics");
            var percent = book.createCellStyle(); percent.setDataFormat(book.createDataFormat().getFormat("0.00%"));
            for (int i=0; i<3; i++) {
                var row = sheet.createRow(i+3);
                for (int j=0; j<3; j++) {
                    var cell = row.createCell(j+1);
                    if (j==0 || i==0) cell.setCellValue(GRID[i][j]);
                    else {
                        cell.setCellValue(Double.parseDouble(GRID[i][j].replace("%", ""))/100);
                        cell.setCellStyle(percent);
                    }
                }
            }
            book.createSheet("Blank");
            var second = book.createSheet("Fees");
            var header = second.createRow(0);
            header.createCell(0).setCellValue("Product"); header.createCell(1).setCellValue("Gap"); header.createCell(2).setCellValue("Amount");
            var row = second.createRow(5); row.createCell(0).setCellValue("A|B");
            var number = row.createCell(2); number.setCellValue(1234.5);
            var fixed = book.createCellStyle(); fixed.setDataFormat(book.createDataFormat().getFormat("#,##0.00")); number.setCellStyle(fixed);
            var last = second.createRow(6); last.createCell(0).setCellValue("  =HYPERLINK(1)"); last.createCell(1).setCellFormula("SUM(20,22)"); last.createCell(2).setCellValue(-3);
            book.write(out);
            return out.toByteArray();
        }
    }

    @Test void wordKeepsBodyOrderAndHeadingPath() throws Exception {
        var blocks = parser.parse("report.DOCX", DOCX, word()).orElseThrow().blocks();
        assertThat(blocks).extracting("modality").containsExactly("text","text","text","table","text");
        assertThat(blocks.get(2).text()).isEqualTo("Before");
        assertThat(blocks.get(3).sectionHeading()).isEqualTo("Metrics / Results");
        assertThat(blocks.get(3).text()).isEqualTo("| Model | Accuracy | Recall |\n| --- | --- | --- |\n| Alpha | 96.88% | 89.50% |\n| Beta | 93.75% | 87.25% |");
        assertThat(blocks.getLast().text()).isEqualTo("After");
    }

    @Test void workbookRetainsSparseColumnsFormatsAndPhysicalRanges() throws Exception {
        var doc = parser.parse("report.xlsx", XLSX, excel()).orElseThrow();
        assertThat(doc.blocks()).extracting("sheetName").containsExactly("Metrics", "Fees");
        assertThat(doc.blocks().getFirst().text()).contains("| Alpha | 96.88% | 89.50% |");
        var second = doc.blocks().getLast();
        assertThat(second.pageNo()).isEqualTo(3);
        assertThat(second.text()).contains("| A\\|B |  | 1,234.50 |");
        assertThat(second.truncated()).isFalse();
        var chunks = engine.chunkStructuredDocument("id", "report.xlsx", doc.blocks(), A.id());
        assertThat(chunks).hasSize(2);
        assertThat(chunks.getFirst().getMetadata()).containsEntry("sheetName", "Metrics").containsEntry("rowStart", 4)
                .containsEntry("rowEnd", 6).containsEntry("truncated", false).containsEntry("modality", "table");
    }

    @Test void neverEvaluatesFormulasAndGuardsFormulaLikeStrings() throws Exception {
        var table = parser.parse("a.xlsx", XLSX, excel()).orElseThrow().blocks().getLast();
        assertThat(table.text()).contains("'  =HYPERLINK(1)", "[formula omitted]", "-3").doesNotContain("SUM(", "42");
    }

    @Test void truncatesOnRowBoundaryAndStillVisitsNextSheet() throws Exception {
        try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var first = book.createSheet("Large");
            for (int i=0; i<1001; i++) first.createRow(i).createCell(0).setCellValue("r"+i);
            book.createSheet("Tail").createRow(1).createCell(0).setCellValue("end");
            book.write(out);
            var blocks = parser.parse("big.xlsx", XLSX, out.toByteArray()).orElseThrow().blocks();
            assertThat(blocks.getFirst().truncated()).isTrue();
            assertThat(blocks.getFirst().rowEnd()).isEqualTo(1000);
            assertThat(blocks.getFirst().text()).endsWith("| r999 |").doesNotContain("r1000");
            assertThat(blocks.getLast().sheetName()).isEqualTo("Tail");
        }
    }

    @Test void htmlOnlyEmitsVisibleTextAndTablesInOrder() {
        String html = """
                <!doctype html><html><body onload="bad()"><h1>Top</h1><p>Before <b>bold</b></p>
                <script>bad()</script><style>bad</style><iframe src="https://example.invalid">bad</iframe>
                <p hidden>bad</p><div aria-hidden="TRUE">bad</div><span style="display: none !important">bad</span>
                <img src="https://example.invalid" onerror="bad()"><table onclick="bad()">
                <tr><th>Name</th><th>Cost</th></tr><tr><td>Alpha</td><td>12</td></tr></table>
                <p>After</p></body></html>""";
        var blocks = parser.parse("a.html", "text/html; charset=UTF-8", html.getBytes(UTF_8)).orElseThrow().blocks();
        assertThat(blocks).extracting("modality").containsExactly("text", "text", "table", "text");
        assertThat(blocks).extracting("text").containsExactly("Top", "Before bold", "| Name | Cost |\n| --- | --- |\n| Alpha | 12 |", "After");
        assertThat(blocks.get(2).sectionHeading()).isEqualTo("Top");
    }

    @Test void activeOrHiddenOnlyHtmlIsRejected() {
        assertThatThrownBy(() -> parser.parse("a.html", "text/html", "<script>bad()</script><p style='visibility: hidden'>bad</p>".getBytes(UTF_8)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectsSpoofedEncryptedAndTruncatedPackages() throws Exception {
        byte[] valid = word();
        for (byte[] bad : List.of(new byte[]{(byte)0xd0,(byte)0xcf,17,(byte)0xe0}, new byte[]{80,75,3,4},
                Arrays.copyOf(valid,valid.length-22), excel())) {
            assertThatThrownBy(() -> parser.parse("a.docx", DOCX, bad)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> parser.parse("a.xlsx", XLSX, valid)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void rejectsInflationAndCellBombsBeforeOpeningPoi() throws Exception {
        for (byte[] payload : List.of(new byte[16*1024*1024+1], ("<doc>"+"<tc/>".repeat(10001)+"</doc>").getBytes(UTF_8))) {
            var out = new ByteArrayOutputStream();
            try (var zip = new ZipOutputStream(out)) {
                zip.putNextEntry(new ZipEntry("word/document.xml")); zip.write(payload);
            }
            assertThatThrownBy(() -> parser.parse("a.docx",DOCX,out.toByteArray())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("预算");
        }
    }

    @Test void rejectsMimeAndSignatureDisagreements() throws Exception {
        try (var ignored = UserContext.open(A)) {
            var manager = docs();
            for (var invalid : List.of(file("a.docx","application/zip",word()), file("a.xlsx",DOCX,excel()),
                    file("a.pdf","application/pdf",word()), file("a.txt","text/plain",word()), file("a.md","image/png",new byte[]{65}),
                    file("a.png","image/png",new byte[]{1}),file("a.jpg","image/jpeg",new byte[]{1}), source("a.html"),
                    file("a.html","text/html","plain".getBytes(UTF_8)))) {
                assertThatThrownBy(() -> manager.upload(invalid)).isInstanceOf(IllegalArgumentException.class);
            }
            verifyNoInteractions(store);
        }
    }

    private void verifyTriples(String name, String mime, byte[] data) throws Exception {
        try (var ignored = UserContext.open(A)) {
            var entry = docs().upload(file(name,mime,data));
            var restored = docs().detail(entry.id());
            var chunks = engine.chunkStructuredDocument(entry.id(),name,restored.blocks(),A.id());
            var table = chunks.stream().filter(c -> "table".equals(c.getMetadata().get("modality"))).findFirst().orElseThrow();
            var evidence = List.of(new CitationVerifier.EvidenceChunk(table.getId(),name,table.getText(),"table",1));
            var verifier = new CitationVerifier();
            assertThat(verifier.verify("Alpha Accuracy 96.88%[1].", evidence).supportedSentenceCount()).isEqualTo(1);
            for (String wrong : List.of("Alpha Accuracy 93.75%[1].", "Alpha Accuracy 89.50%[1].")) {
                var result = verifier.verify(wrong,evidence);
                assertThat(result.supportedSentenceCount()).isZero();
                assertThat(result.evidenceSpans().getFirst().misboundTableClaims()).isNotEmpty();
                assertThat(result.evidenceSpans().getFirst().unsupportedNumericValues()).isEmpty();
            }
        }
    }
    @Test void wordRejectsBothRowAndColumnSwaps() throws Exception { verifyTriples("a.docx",DOCX,word()); }
    @Test void spreadsheetRejectsBothRowAndColumnSwaps() throws Exception { verifyTriples("a.xlsx",XLSX,excel()); }

    @Test void repositorySkipsSecretsUnsafePathsAndDisguisedBinary() throws Exception {
        try (var ignored = UserContext.open(A)) {
            var manager = docs();
            var excluded = spy(source("config/.env.local"));
            var result = manager.uploadBatch(List.of(source("src/Foo.java"), source("readme.md"), source(".env"), excluded,
                    source("foo.KEY"), source("x.pem"), source(".env.sample.py"), source("../unsafe.py"), source(".git/config.py"),
                    file("image.js", "text/plain", new byte[]{0,1,2}), source("x.exe")));
            verify(excluded, never()).getInputStream();
            assertThat(result.skipped()).isEqualTo(9);
            assertThat(result.documents()).extracting("filename").containsExactly("src/Foo.java", "readme.md");
            assertThat(result.documents()).allMatch(d -> d.text().isEmpty() && d.owner().equals(A.id()));
            assertThat(manager.detail(result.documents().getFirst().id()).text()).isEqualTo("privateFixtureText");
        }
    }

    @Test void rejectsAllExcludedAndOversizedBatchesBeforeIndexing() throws Exception {
        try (var ignored = UserContext.open(A)) {
            var manager = docs();
            assertThatThrownBy(() -> manager.uploadBatch(List.of(source(".env"), source("a.key")))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> manager.uploadBatch(Collections.nCopies(31, source("file.ts")))).hasMessageContaining("30");
            var huge = file("x.java", "text/plain", new byte[LIMIT]);
            assertThatThrownBy(() -> manager.uploadBatch(List.of(huge,source(".env")))).hasMessageContaining("5 MB");
            verifyNoInteractions(store);
        }
    }

    @Test void exactFiveMiBIsAllowedButOneByteOverFails() throws Exception {
        try (var ignored = UserContext.open(A)) {
            var manager = docs();
            var bytes = ("<p>ok</p>"+" ".repeat(LIMIT-9)).getBytes(UTF_8);
            assertThat(bytes.length).isEqualTo(LIMIT);
            assertThat(manager.upload(file("a.html", "text/html", bytes)).text()).isEqualTo("ok");
            assertThatThrownBy(() -> manager.upload(file("a.txt", "text/plain", new byte[LIMIT+1]))).hasMessageContaining("5 MB");
        }
    }

    @Test void failedBatchCleansUpPreviousFilesAndDoesNotPublish() throws Exception {
        try (var ignored = UserContext.open(A)) {
            var manager = docs();
            doNothing().doThrow(new IllegalStateException()).when(store).add(anyList());
            assertThatThrownBy(() -> manager.uploadBatch(List.of(source("a.py"),source("b.java")))).isInstanceOf(IllegalStateException.class);
            assertThat(manager.list()).isEmpty();
            assertThat(engine.indexedChunkCount()).isZero();
            assertThat(docs().list()).isEmpty();
            assertThat(bus.recent(A.id(),10)).isEmpty();
        }
    }

    @Test void eventsOnlyExposeAllowlistedMeasurementsToTheOwner() throws Exception {
        try (var ignored = UserContext.open(A)) {
            var manager = docs();
            var entry = manager.upload(file("private.docx",DOCX,word()));
            manager.uploadBatch(List.of(source("private.py")));
            var events = bus.recent(A.id(),10);
            assertThat(events).hasSize(2).allMatch(e -> e.eventType()==AgentRuntimeEvent.EventType.KNOWLEDGE_INGESTED);
            assertThat(events.getFirst().metrics()).containsOnlyKeys("format","chunkCount","tableCount","durationMs")
                    .containsEntry("format","docx").containsEntry("tableCount",1L).containsEntry("chunkCount",(long)entry.chunks());
            assertThat(events.getLast().metrics()).containsEntry("format","code");
            assertThat(json.writeValueAsString(events)).doesNotContain("private", "Alpha", "Metrics");
            assertThat(bus.recent(B.id(),10)).isEmpty();
        }
    }

    @Test void differentOwnerCannotListReadDeleteOrReindex() throws Exception {
        var manager = docs();
        String id;
        try (var ignored = UserContext.open(A)) {
            id = manager.uploadBatch(List.of(source("src/a.py"))).documents().getFirst().id();
        }
        try (var ignored = UserContext.open(B)) {
            assertThat(manager.list()).isEmpty();
            assertThatThrownBy(() -> manager.detail(id)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> manager.reindex(id)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> manager.delete(id)).isInstanceOf(IllegalArgumentException.class);
            assertThat(engine.search("privateFixtureText",B.id(),5,HybridRetrievalEngine.Mode.BM25_ONLY,List.of())).isEmpty();
        }
    }

    private MockMvc mvc(KnowledgeDocuments manager,String token) {
        var factory = new StaticListableBeanFactory(Map.of("knowledgeDocuments",manager));
        var api = new KnowledgeController(factory.getBeanProvider(KnowledgeDocuments.class),factory.getBeanProvider(KnowledgeService.class));
        return MockMvcBuilders.standaloneSetup(api).setControllerAdvice(new WorkspaceErrors()).addFilters(new InternalApiTokenFilter(token)).build();
    }

    @Test void noCredentialsNeverInheritLocalAdminForIngest() throws Exception {
        var manager = docs();
        for (String token : List.of("", "fixture")) {
            var client = mvc(manager,token);
            client.perform(multipart(BATCH).file(source("a.py")).contextPath("/api")).andExpect(status().isUnauthorized());
            client.perform(multipart("/api/ai/knowledge").file(source("a.txt")).contextPath("/api")).andExpect(status().isUnauthorized());
        }
        verifyNoInteractions(store);
    }

    @Test void authenticatedMultipartBatchUsesProxyIdentityNotClientParam() throws Exception {
        var client = mvc(docs(),"fixture");
        client.perform(multipart(BATCH).file(source("first.java")).file(source("second.py")).file(source(".env"))
                .contextPath("/api").header("X-Internal-Token","fixture").header("X-User-Id",A.id()).header("X-User-Role","user").param("owner",B.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.documents.length()").value(2))
                .andExpect(jsonPath("$.documents[0].owner").value(A.id())).andExpect(jsonPath("$.skipped").value(1));
    }

    @Test void mergedWordCellDoesNotShiftFollowingValue() throws Exception {
        try (var doc = new XWPFDocument(); var out = new ByteArrayOutputStream()) {
            var grid = doc.createTable(2,3);
            for (int i=0; i<3; i++) grid.getRow(0).getCell(i).setText(GRID[0][i]);
            var row = grid.getRow(1);
            row.removeCell(2);
            row.getCell(0).getCTTc().addNewTcPr().addNewGridSpan().setVal(java.math.BigInteger.TWO);
            row.getCell(0).setText("Alpha");
            row.getCell(1).setText("89.50%");
            doc.write(out);
            var result = parser.parse("a.docx",DOCX,out.toByteArray()).orElseThrow();
            assertThat(result.blocks().getFirst().text()).endsWith("| Alpha |  | 89.50% |");
        }
    }

    @Test void htmlHiddenClassesAndSpansKeepTheCorrectColumn() {
        String html = """
                <style>.omit, #gone { display: none }</style><span class='omit'>ignored</span><p id='gone'>ignored</p>
                <table><tr><th>Name</th><th>Cost</th><th>Time</th></tr>
                <tr><td rowspan='2'>Beta</td><td>10</td><td>5</td></tr><tr><td>11</td><td>6</td></tr>
                <tr><td colspan='2'>Alpha</td><td>7</td></tr></table>""";
        var blocks = parser.parse("data.html","text/html",html.getBytes(UTF_8)).orElseThrow().blocks();
        assertThat(blocks).hasSize(1);
        assertThat(blocks.getFirst().text()).endsWith("| Beta | 10 | 5 |\n| Beta | 11 | 6 |\n| Alpha |  | 7 |");
    }

    @Test void acceptsThirtySourcesAtTheInclusiveFileLimit() throws Exception {
        try (var ignored = UserContext.open(A)) {
            var files = new ArrayList<org.springframework.web.multipart.MultipartFile>();
            for (int i=0; i<30; i++) files.add(source("src/File"+i+".java"));
            var batch = docs().uploadBatch(files);
            assertThat(batch.documents()).hasSize(30);
            assertThat(batch.skipped()).isZero();
            assertThat(bus.recent(A.id(), 31)).hasSize(30);
        }
    }
}
