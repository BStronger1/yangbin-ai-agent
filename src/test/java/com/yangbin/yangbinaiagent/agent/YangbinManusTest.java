package com.yangbin.yangbinaiagent.agent;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.ToolCallback;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;

/** Offline behavioral regression: never boots configured providers, MCP clients or network tools. */
class YangbinManusTest {
    @Test
    void runCompletesUsingOnlyLocalModelFixture() {
        var calls=new AtomicInteger();
        var agent=new YangbinManus(new ToolCallback[0],prompt->{
            calls.incrementAndGet();
            assertThat(prompt.getInstructions()).anySatisfy(message->assertThat(message.getText()).contains("离线任务"));
            return new ChatResponse(List.of(new Generation(new AssistantMessage("离线任务已完成"))));
        });
        assertThat(agent.run("离线任务")).contains("离线任务已完成");
        assertThat(agent.getTerminalStatus()).isEqualTo("SUCCEEDED");
        assertThat(calls).hasValue(1);
    }
}
