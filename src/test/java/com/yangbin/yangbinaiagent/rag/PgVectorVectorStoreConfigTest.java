package com.yangbin.yangbinaiagent.rag;

import com.pgvector.PGvector;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PGobject;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.BatchingStrategy;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real PgVectorStore/config behavior, with only JDBC and embedding transports replaced locally. */
class PgVectorVectorStoreConfigTest {
    @Test
    @SuppressWarnings("unchecked")
    void pgVectorVectorStore() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        var embedding = mock(EmbeddingModel.class);
        var loader = mock(LoveAppDocumentLoader.class);
        var seed = new Document("内置知识库加载样例", Map.of("filename", "离线样例.md"));
        when(loader.loadMarkdowns()).thenReturn(List.of(seed));
        when(embedding.embed(anyList(), any(EmbeddingOptions.class), any(BatchingStrategy.class)))
                .thenAnswer(invocation -> ((List<Document>) invocation.getArgument(0)).stream().map(document -> vector()).toList());
        when(embedding.embed(anyString())).thenReturn(vector());

        // Execute the actual store's prepared-statement callbacks; no DataSource/connection exists.
        var rows = new LinkedHashMap<String, Map<Integer, Object>>();
        when(jdbc.batchUpdate(anyString(), any(BatchPreparedStatementSetter.class))).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            assertTrue(sql.contains("INSERT INTO") && sql.contains("vector_store"));
            var setter = (BatchPreparedStatementSetter) invocation.getArgument(1);
            int[] counts = new int[setter.getBatchSize()];
            for (int index = 0; index < setter.getBatchSize(); index++) {
                var values = new HashMap<Integer, Object>();
                var statement = mock(PreparedStatement.class);
                doAnswer(call -> { values.put(call.getArgument(0), call.getArgument(1)); return null; })
                        .when(statement).setObject(anyInt(), any());
                doAnswer(call -> { values.put(call.getArgument(0), call.getArgument(1)); return null; })
                        .when(statement).setString(anyInt(), anyString());
                setter.setValues(statement, index);
                assertInstanceOf(UUID.class, values.get(1));
                assertInstanceOf(PGvector.class, values.get(4));
                assertEquals(values.get(2), values.get(5));
                assertEquals(values.get(3), values.get(6));
                rows.put(values.get(1).toString(), values);
                counts[index] = 1;
            }
            return counts;
        });
        var config = new PgVectorVectorStoreConfig();
        ReflectionTestUtils.setField(config, "loveAppDocumentLoader", loader);
        var store = assertInstanceOf(PgVectorStore.class, config.pgVectorVectorStore(jdbc, embedding));
        assertEquals(PgVectorStore.PgDistanceType.COSINE_DISTANCE, store.getDistanceType());
        assertEquals(seed.getText(), rows.get(seed.getId()).get(2));
        verify(loader).loadMarkdowns();

        // Spring normally invokes this lifecycle method; run it explicitly against mocked JDBC.
        var ddl = new ArrayList<String>();
        doAnswer(invocation -> { ddl.add(invocation.getArgument(0)); return null; }).when(jdbc).execute(anyString());
        store.afterPropertiesSet();
        assertTrue(ddl.stream().anyMatch(sql -> sql.contains("CREATE TABLE") && sql.contains("vector(1536)")));
        assertTrue(ddl.stream().anyMatch(sql -> sql.contains("USING HNSW") && sql.contains("vector_cosine_ops")));

        List<Document> documents = List.of(
                new Document("yangbin的编程导航有什么用？学编程啊，做项目啊", Map.of("meta1", "meta1")),
                new Document("程序员yangbin的原创项目教程 codefather.cn"),
                new Document("yangbin这小伙子比较帅气", Map.of("meta2", "meta2")));
        store.add(documents);
        assertEquals(4, rows.size());
        assertEquals(documents.get(2).getText(), rows.get(documents.get(2).getId()).get(2));

        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Document>>any(), any(Object[].class)))
                .thenAnswer(invocation -> {
                    String sql = invocation.getArgument(0);
                    assertTrue(sql.contains("vector_store") && sql.contains("<=>"));
                    Object[] arguments = (Object[]) invocation.getRawArguments()[2];
                    assertInstanceOf(PGvector.class, arguments[0]);
                    assertEquals(arguments[0], arguments[1]);
                    assertEquals(0.3, ((Number) arguments[2]).doubleValue(), 1e-9);
                    assertEquals(3, arguments[3]);
                    var row = rows.get(documents.getFirst().getId());
                    var resultSet = mock(ResultSet.class);
                    when(resultSet.getString("id")).thenReturn(documents.getFirst().getId());
                    when(resultSet.getString("content")).thenReturn((String) row.get(2));
                    var metadata = new PGobject(); metadata.setType("json"); metadata.setValue((String) row.get(3));
                    when(resultSet.getObject("metadata", PGobject.class)).thenReturn(metadata);
                    when(resultSet.getFloat("distance")).thenReturn(0.1f);
                    RowMapper<Document> mapper = invocation.getArgument(1);
                    return List.of(mapper.mapRow(resultSet, 0));
                });
        var results = store.similaritySearch(SearchRequest.builder().query("怎么学编程啊").topK(3).similarityThreshold(0.7).build());
        assertEquals(1, results.size());
        assertEquals(documents.getFirst().getId(), results.getFirst().getId());
        assertEquals(documents.getFirst().getText(), results.getFirst().getText());
        assertEquals("meta1", results.getFirst().getMetadata().get("meta1"));
        assertEquals(0.9, results.getFirst().getScore(), 1e-6);
        verify(embedding).embed("怎么学编程啊");
        verify(jdbc, never()).getDataSource();
    }

    private static float[] vector() {
        float[] vector = new float[1536];
        vector[0] = 1;
        return vector;
    }
}
