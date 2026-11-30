package com.yangbin.yangbinaiagent.rag;
import org.springframework.ai.document.Document;
import java.util.List;
/** Returns one finite relevance score per candidate in the same order. */
@FunctionalInterface
public interface Reranker { List<Double> rerank(String query, List<Document> candidates); }
