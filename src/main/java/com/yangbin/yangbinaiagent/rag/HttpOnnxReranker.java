package com.yangbin.yangbinaiagent.rag;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.document.Document;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Optional local ONNX sidecar protocol: POST {query,documents:[text]} -> {scores:[number]}. */
public final class HttpOnnxReranker implements Reranker {
    private final String url;
    private final Reranker fallback;
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofMillis(120)).build();
    private final ObjectMapper json=new ObjectMapper();
    public HttpOnnxReranker(String url,Reranker fallback){this.url=url;this.fallback=fallback;}
    public List<Double> rerank(String query,List<Document> candidates){
        java.util.concurrent.CompletableFuture<HttpResponse<String>> pending=null;
        try{
            if(url==null||url.isBlank())return fallback.rerank(query,candidates);
            var request=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMillis(120)).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("query",query,"documents",candidates.stream().map(Document::getText).toList())))).build();
            pending=client.sendAsync(request,HttpResponse.BodyHandlers.ofString());
            var response=pending.get(120,TimeUnit.MILLISECONDS);
            if(response.statusCode()!=200)throw new IllegalStateException("Reranker unavailable");
            var node=json.readTree(response.body()).path("scores");if(!node.isArray()||node.size()!=candidates.size())throw new IllegalArgumentException("Invalid reranker shape");
            var scores=new ArrayList<Double>();for(var item:node){if(!item.isNumber()||!Double.isFinite(item.asDouble()))throw new IllegalArgumentException("Invalid score");scores.add(item.asDouble());}return scores;
        }catch(Exception ignored){if(pending!=null)pending.cancel(true);if(ignored instanceof InterruptedException)Thread.currentThread().interrupt();return fallback.rerank(query,candidates);}
    }
}
