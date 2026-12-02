package com.yangbin.yangbinaiagent.demo.rag;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.rag.Query;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Exercise real ChatClient + MultiQueryExpander parsing, replacing only the model transport. */
class MultiQueryExpanderDemoTest {
    // The existing teaching demo uses this hardcoded query inside expand(String).
    // This test does not claim arbitrary caller input is forwarded or test model quality.
    private static final String DEMO_QUERY = "谁是程序员yangbin啊？";

    @Test
    void expand() {
        var model = mock(ChatModel.class);
        var variants = List.of("程序员yangbin的背景是什么？", "yangbin有哪些编程项目？", "在哪里了解yangbin的教程？");
        when(model.call(any(Prompt.class))).thenReturn(response(String.join("\n", variants)));
        var demo = new MultiQueryExpanderDemo(model);
        List<Query> queries = demo.expand(DEMO_QUERY);
        assertEquals(List.of(DEMO_QUERY, variants.get(0), variants.get(1), variants.get(2)), queries.stream().map(Query::text).toList());
        var prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompt.capture());
        assertTrue(prompt.getValue().getContents().contains(DEMO_QUERY));
        assertTrue(prompt.getValue().getContents().contains("3 different versions"));
    }

    @Test
    void malformedExpansionFallsBackToOriginalDemoQuery() {
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(response("只有一个变体，不符合三条结果契约"));
        var queries = new MultiQueryExpanderDemo(model).expand(DEMO_QUERY);
        assertEquals(List.of(DEMO_QUERY), queries.stream().map(Query::text).toList());
        verify(model).call(any(Prompt.class));
    }

    private static ChatResponse response(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
}
