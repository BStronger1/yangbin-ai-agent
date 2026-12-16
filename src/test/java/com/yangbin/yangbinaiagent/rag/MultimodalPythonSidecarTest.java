package com.yangbin.yangbinaiagent.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.itextpdf.kernel.pdf.*;
import com.itextpdf.kernel.pdf.canvas.parser.PdfTextExtractor;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.work.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.mock.web.MockMultipartFile;
import java.nio.file.*;
import java.net.URI;
import java.net.http.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Explicitly selected integration suite. Requires local --generate-only corpus and Python, never a provider. */
class MultimodalPythonSidecarTest {
    @TempDir Path temporary;
    final ObjectMapper json = new ObjectMapper();
    Path experiment() {
        String path=System.getProperty("mm002.experiment.dir");
        if(path==null)throw new IllegalStateException("Run with -Dmm002.experiment.dir=<local multimodal-rag directory>");
        return Path.of(path).toAbsolutePath().normalize();
    }

    /** Optional isolated output for repeat regression runs without replacing frozen MM002 artifacts. */
    Path output(String relative, Path legacy) throws java.io.IOException {
        String directory=System.getProperty("mm002.output.dir");
        Path destination=directory==null?legacy:Path.of(directory).toAbsolutePath().normalize().resolve(relative);
        Files.createDirectories(destination.toAbsolutePath().getParent());
        return destination;
    }

    @Test void exportActualItextAndUnchangedJavaChunkerForAllTwentyFourPdfs() throws Exception {
        Path corpus=experiment().resolve("corpus");var documents=new TreeMap<String,Object>();
        var engine=new HybridRetrievalEngine();
        for(int i=1;i<=24;i++) {
            String id="doc-%02d".formatted(i);Path file=corpus.resolve(id+".pdf");
            var pages=new ArrayList<String>();var text=new StringBuilder();
            try(var pdf=new PdfDocument(new PdfReader(file.toString()))) {
                assertThat(pdf.getNumberOfPages()).isBetween(1,100);
                for(int p=1;p<=pdf.getNumberOfPages();p++){String page=PdfTextExtractor.getTextFromPage(pdf.getPage(p));pages.add(page);text.append(page).append('\n');}
            }
            // Exactly the production legacy ingestion path: concatenate all pages, then the old chunker.
            var chunks=engine.chunkDocument(id,file.getFileName().toString(),text.toString(),"admin").stream()
                    .filter(d->!d.getText().isBlank()).map(d->Map.of("id",d.getId(),"text",d.getText(),"pageNo",0)).toList();
            documents.put(id,Map.of("pages",pages,"chunks",chunks,"sha256",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))));
            if(i>=19)assertThat(text.toString()).isBlank();
        }
        json.writerWithDefaultPrettyPrinter().writeValue(output("itext_extraction.json",corpus.resolve("itext_extraction.json")).toFile(),
                Map.of("extractor","iText 9.1.0","chunker","HybridRetrievalEngine.chunkDocument (unchanged 600/80)","documents",documents));
        assertThat(documents).hasSize(24);
    }

    @Test void realPythonHttpParsesPdfAndPreprocessedPngThroughJavaIngestion() throws Exception {
        Path directory=experiment(),log=temporary.resolve("parser.log");
        String python=System.getProperty("mm002.python","python");
        var process=new ProcessBuilder(python,"-B",directory.resolve("parser_sidecar.py").toString(),"--host","127.0.0.1","--port","0","--backend","stdlib")
                .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        var report=new LinkedHashMap<String,Object>();
        try(var identity=UserContext.open(UserContext.ADMIN)) {
            String endpoint=null;long deadline=System.nanoTime()+Duration.ofSeconds(15).toNanos();
            while(System.nanoTime()<deadline&&process.isAlive()) {
                String output=Files.exists(log)?Files.readString(log):"";
                var match=Pattern.compile("http://127\\.0\\.0\\.1:(\\d+)").matcher(output);
                if(match.find()){endpoint=match.group();break;}Thread.sleep(50);
            }
            assertThat(endpoint).as("Python sidecar startup; see captured local log").isNotNull();
            try(var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
                var health=client.send(HttpRequest.newBuilder(URI.create(endpoint+"/health")).timeout(Duration.ofSeconds(2)).GET().build(),HttpResponse.BodyHandlers.ofString());
                assertThat(health.statusCode()).isEqualTo(200);assertThat(json.readTree(health.body()).path("vlmEnabled").asBoolean()).isFalse();
            }
            var parser=new MultimodalDocumentParser(json,endpoint+"/v1/parse-document",15000,true);
            var loader=mock(LoveAppDocumentLoader.class);when(loader.loadMarkdowns()).thenReturn(List.of());
            var docs=new KnowledgeDocuments(mock(VectorStore.class),loader,json,temporary.resolve("knowledge").toString(),new HybridRetrievalEngine(),parser,new VisionFallbackClient(json,"",1000));
            var modes=new TreeMap<String,Integer>();int previews=0;
            for(int i=1;i<=24;i++) {
                String filename="doc-%02d.pdf".formatted(i);byte[] bytes=Files.readAllBytes(directory.resolve("corpus").resolve(filename));
                var entry=docs.upload(new MockMultipartFile("file",filename,"application/pdf",bytes));
                assertThat(entry.parseMode()).as(filename).isEqualTo("multimodal_sidecar");assertThat(entry.blocks()).isNotEmpty();
                for(var b:entry.blocks()) {
                    modes.merge(b.modality(),1,Integer::sum);
                    if(!b.previewAssetId().isBlank()){assertThat(docs.asset(entry.id(),b.previewAssetId()).bytes()).isNotEmpty();previews++;}
                }
            }
            byte[] scan=Files.readAllBytes(directory.resolve("corpus/doc-19-scan-1.png"));
            var imageEntry=docs.upload(new MockMultipartFile("file","scan.png","image/png",scan));
            assertThat(imageEntry.parseMode()).isEqualTo("multimodal_sidecar");
            assertThat(imageEntry.blocks()).anyMatch(b->b.modality().equals("ocr_page"));
            assertThat(docs.asset(imageEntry.id(),imageEntry.blocks().getFirst().previewAssetId()).bytes()).isNotEmpty();
            byte[] negative=Files.readAllBytes(directory.resolve("corpus/negative-low-contrast.png"));
            assertThatThrownBy(()->docs.upload(new MockMultipartFile("file","negative.png","image/png",negative))).hasMessageContaining("没有可索引文本");
            report.put("pdfUploads",24);report.put("preprocessedPngUploads",1);report.put("previewReferencesRead",previews);report.put("blockModalities",modes);
            report.put("pureVisualNegative","Rejected: no OCR model and no synthetic accessibility layer");
            report.put("network","loopback only; VLM disabled");report.put("boundary","Synthetic PDF accessibility metadata and PNG pixel strip; not general visual OCR");
            Path receipt=output("java-python.json",Path.of("target/mm002-java-python.json"));json.writerWithDefaultPrettyPrinter().writeValue(receipt.toFile(),report);
        } finally {
            process.destroy();if(!process.waitFor(5,java.util.concurrent.TimeUnit.SECONDS))process.destroyForcibly().waitFor();
        }
    }
}
