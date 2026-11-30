package com.yangbin.yangbinaiagent.rag;

import org.springframework.ai.document.Document;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;

@Configuration
@ConditionalOnProperty(name="app.rag.enabled", havingValue="true")
public class LoveAppVectorStoreConfig {
    @Bean
    VectorStore loveAppVectorStore(LoveAppDocumentLoader loader,
            @Value("${app.rag.embedding-base-url}") String baseUrl,
            @Value("${app.rag.embedding-api-key:local}") String apiKey,
            @Value("${app.rag.embedding-model}") String model,
            @Value("${app.rag.index-dir:tmp/rag}") String directory) throws Exception {
        var api = OpenAiApi.builder().baseUrl(baseUrl.replaceAll("/+$", "")).apiKey(apiKey).build();
        var embedding = new OpenAiEmbeddingModel(api, MetadataMode.EMBED,
                OpenAiEmbeddingOptions.builder().model(model).build());
        var store = SimpleVectorStore.builder(embedding).build();
        List<Document> chunks = new ArrayList<>();
        var groups = new java.util.TreeMap<String,StringBuilder>();
        for(Document doc:loader.loadMarkdowns()) groups.computeIfAbsent(String.valueOf(doc.getMetadata().get("filename")),k->new StringBuilder()).append(doc.getText()).append("\n");
        var chunker = new HybridRetrievalEngine();
        groups.forEach((name,text)->chunks.addAll(chunker.chunkDocument("builtin-"+name,name,text.toString(),"public")));
        if (chunks.isEmpty()) throw new IllegalStateException("Knowledge documents are missing");
        var digest = MessageDigest.getInstance("SHA-256");
        digest.update((model+baseUrl+"structure600-overlap80-owner-v3").getBytes(StandardCharsets.UTF_8));
        for (Document d:chunks) digest.update((d.getMetadata()+d.getText()).getBytes(StandardCharsets.UTF_8));
        Path dir=Path.of(directory); Files.createDirectories(dir);
        Path file=dir.resolve(HexFormat.of().formatHex(digest.digest())+".json");
        if (Files.isRegularFile(file)) store.load(file.toFile());
        else { store.add(chunks); store.save(file.toFile()); }
        return store;
    }
}
