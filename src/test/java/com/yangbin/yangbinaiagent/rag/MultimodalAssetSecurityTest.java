package com.yangbin.yangbinaiagent.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangbin.yangbinaiagent.security.UserContext;
import com.yangbin.yangbinaiagent.work.VisionFallbackClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real filesystem link attacks and failure recovery; no assumptions or skipped cases. */
class MultimodalAssetSecurityTest {
    @TempDir Path temporary;
    final ObjectMapper json=new ObjectMapper();
    final String docId="12345678-1234-1234-1234-123456789012";

    @Test void realDirectoryLinkBlocksReadWriteAndDeleteWithoutTouchingTarget() throws Exception {
        Path root=Files.createDirectories(temporary.resolve("knowledge"));
        Path outside=Files.createDirectories(temporary.resolve("unrelated"));
        Path sentinel=outside.resolve("keep.txt");Files.writeString(sentinel,"untouched");
        Path link=root.resolve("assets/admin").resolve(docId);Files.createDirectories(link.getParent());
        directoryLink(link,outside);
        try {
            var assets=new KnowledgeAssets(root,json);
            assertThatThrownBy(()->KnowledgeAssets.checked(link.resolve("page.bin"))).isInstanceOf(IOException.class);
            assertThatThrownBy(()->assets.save("admin",docId,Map.of("page",new MultimodalDocumentParser.PreviewAsset("page","image/png",png())))).isInstanceOf(IOException.class);
            assertThatThrownBy(()->assets.read("admin",docId,"page")).isInstanceOf(IOException.class);
            assertThatThrownBy(()->assets.delete("admin",docId)).isInstanceOf(IOException.class);
            assertThat(Files.readString(sentinel)).isEqualTo("untouched");
            try(var files=Files.list(outside)){assertThat(files.map(p->p.getFileName().toString()).toList()).containsExactly("keep.txt");}
        } finally { Files.deleteIfExists(link); }
        assertThat(Files.exists(sentinel)).isTrue();
    }

    @Test void failedUploadRemovesAssetsEvenWhenDenseRollbackAlsoFails() throws Exception {
        Path root=temporary.resolve("knowledge");var store=mock(VectorStore.class);var engine=new HybridRetrievalEngine();
        doThrow(new IllegalStateException("embedding unavailable")).when(store).add(anyList());
        doThrow(new IllegalStateException("dense rollback unavailable")).when(store).delete(anyList());
        var docs=manager(root,store,engine);
        try(var ignored=UserContext.open(UserContext.ADMIN)) {
            assertThatThrownBy(()->docs.upload(upload())).isInstanceOf(IllegalStateException.class);
            assertThat(docs.list()).isEmpty();assertThat(engine.indexedChunkCount()).isZero();
            try(var files=Files.list(root)){assertThat(files.toList()).isEmpty();}
        }
    }

    @Test void linkedAssetMakesDeletionFailClosedAndDocumentRemainsRetryable() throws Exception {
        Path root=temporary.resolve("knowledge");var store=mock(VectorStore.class);var engine=new HybridRetrievalEngine();
        var docs=manager(root,store,engine);
        Path outside=Files.createDirectories(temporary.resolve("unrelated"));Path sentinel=outside.resolve("keep.txt");Files.writeString(sentinel,"untouched");
        try(var ignored=UserContext.open(UserContext.ADMIN)) {
            var entry=docs.upload(upload());Path link=root.resolve("assets/admin").resolve(entry.id()).resolve("zzz-link");
            directoryLink(link,outside);
            try {
                assertThatThrownBy(()->docs.delete(entry.id())).isInstanceOf(IOException.class);
                assertThat(docs.detail(entry.id()).id()).isEqualTo(entry.id());
                assertThat(engine.indexedChunkCount()).isPositive();
                assertThat(Files.exists(root.resolve(entry.id()+".json"))).isTrue();
                assertThat(Files.readString(sentinel)).isEqualTo("untouched");
            } finally { Files.deleteIfExists(link); }
            docs.delete(entry.id());
            assertThat(docs.list()).isEmpty();assertThat(engine.indexedChunkCount()).isZero();
            try(var files=Files.list(root)){assertThat(files.toList()).isEmpty();}
            assertThat(Files.readString(sentinel)).isEqualTo("untouched");
        }
    }

    @Test void failedReindexCleansAssetsIndependentlyOfDenseCleanupFailure() throws Exception {
        Path root=temporary.resolve("knowledge");var store=mock(VectorStore.class);var engine=new HybridRetrievalEngine();
        var docs=manager(root,store,engine);
        try(var ignored=UserContext.open(UserContext.ADMIN)) {
            var entry=docs.upload(upload());
            @SuppressWarnings("unchecked") var entries=(Map<String,KnowledgeDocuments.Entry>)ReflectionTestUtils.getField(docs,"entries");
            entries.put(entry.id(),new KnowledgeDocuments.Entry(entry.id(),entry.filename(),entry.text(),"FAILED",0,false,"retry",entry.owner(),entry.parseMode(),entry.pageCount(),entry.tableCount(),entry.figureCount(),entry.blocks()));
            doThrow(new IllegalStateException("embedding unavailable")).when(store).add(anyList());
            doThrow(new IllegalStateException("dense rollback unavailable")).when(store).delete(anyList());
            assertThatThrownBy(()->docs.reindex(entry.id())).isInstanceOf(IllegalStateException.class);
            assertThat(docs.detail(entry.id()).state()).isEqualTo("FAILED");assertThat(engine.indexedChunkCount()).isZero();
            assertThat(Files.exists(root.resolve("assets/admin").resolve(entry.id()),LinkOption.NOFOLLOW_LINKS)).isFalse();
        }
    }

    private KnowledgeDocuments manager(Path root,VectorStore store,HybridRetrievalEngine engine)throws Exception {
        var loader=mock(LoveAppDocumentLoader.class);when(loader.loadMarkdowns()).thenReturn(List.of());
        var parser=mock(MultimodalDocumentParser.class);when(parser.enabled()).thenReturn(true);
        var block=new MultimodalDocumentParser.ParsedBlock("page","ocr_page",1,"","","Scanned acceptance accuracy 98.5%","");
        when(parser.parse(anyString(),anyString(),any(byte[].class))).thenReturn(Optional.of(new MultimodalDocumentParser.ParsedDocument("multimodal_sidecar",1,List.of(block),Map.of())));
        return new KnowledgeDocuments(store,loader,json,root.toString(),engine,parser,new VisionFallbackClient(json,"",1000));
    }
    private MockMultipartFile upload()throws IOException{return new MockMultipartFile("file","scan.png","image/png",png());}
    private byte[] png()throws IOException{var out=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(48,32,BufferedImage.TYPE_INT_RGB),"png",out);return out.toByteArray();}
    private void directoryLink(Path link,Path target)throws Exception {
        // Both absolute paths are inside this test's temporary directory; never move/delete the target.
        Path base=temporary.toAbsolutePath().normalize();
        assertThat(link.toAbsolutePath().normalize().startsWith(base)).isTrue();
        assertThat(target.toAbsolutePath().normalize().startsWith(base)).isTrue();
        try { Files.createSymbolicLink(link,target.toAbsolutePath()); }
        catch(IOException|UnsupportedOperationException failure) {
            if(!System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("windows"))throw failure;
            var process=new ProcessBuilder("cmd.exe","/d","/c","mklink","/J",link.toAbsolutePath().toString(),target.toAbsolutePath().toString()).redirectErrorStream(true).start();
            boolean finished=process.waitFor(10,TimeUnit.SECONDS);if(!finished)process.destroyForcibly();
            assertThat(finished).as("junction creation completed").isTrue();
            assertThat(process.exitValue()).as(new String(process.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8)).isZero();
        }
        assertThat(Files.exists(link,LinkOption.NOFOLLOW_LINKS)).isTrue();
    }
}
