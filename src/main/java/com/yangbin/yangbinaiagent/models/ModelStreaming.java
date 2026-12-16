package com.yangbin.yangbinaiagent.models;

import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

/** A local capability fallback, never a retry after a remote streaming failure. */
public final class ModelStreaming {
    private ModelStreaming() {}
    public static final class CompletedResponse extends ChatResponse {
        public CompletedResponse(ChatResponse response) { super(response.getResults(), response.getMetadata()); }
    }
    public static Flux<ChatResponse> stream(ChatModel model, Prompt prompt) {
        Flux<ChatResponse> source;
        try { source = model.stream(prompt); }
        catch (UnsupportedOperationException unsupported) { source = null; }
        return source == null ? Flux.defer(() -> Flux.just(new CompletedResponse(model.call(prompt)))) : source;
    }
}
