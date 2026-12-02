package com.yangbin.yangbinaiagent.rag;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class LoveAppDocumentLoaderTest {
    @Test
    void loadMarkdowns() {
        // Exercise the real classpath reader without starting model, database or MCP beans.
        var loader = new LoveAppDocumentLoader(new PathMatchingResourcePatternResolver());
        var documents = loader.loadMarkdowns();
        assertFalse(documents.isEmpty(), "Bundled Markdown documents must actually be read");
        assertTrue(documents.stream().allMatch(document -> document.getText() != null && !document.getText().isBlank()));
        assertEquals(Set.of("单身", "恋爱", "已婚"), documents.stream()
                .map(document -> document.getMetadata().get("status")).collect(Collectors.toSet()));
        assertEquals(3, documents.stream().map(document -> document.getMetadata().get("filename")).distinct().count());
        for (var document : documents) {
            String filename = (String) document.getMetadata().get("filename");
            assertNotNull(filename);
            assertTrue(filename.endsWith(".md"));
            assertTrue(filename.contains((String) document.getMetadata().get("status")));
        }
    }
}
