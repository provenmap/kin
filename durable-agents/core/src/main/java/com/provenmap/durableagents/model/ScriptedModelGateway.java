package com.provenmap.durableagents.model;

import com.provenmap.durableagents.json.Json;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * A model that answers from Java code instead of a network call. Used in tests, in the
 * standalone example's demo mode and in the workflow test runner. Every request it sees is kept,
 * so tests can count calls.
 */
public final class ScriptedModelGateway implements ModelGateway {

    private final Function<ModelRequest, ModelResponse> script;
    private final List<ModelRequest> requests = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger calls = new AtomicInteger();
    private volatile int streamChunkSize = 0;

    public ScriptedModelGateway(Function<ModelRequest, ModelResponse> script) {
        this.script = script;
    }

    /** Streams the response text in chunks of this many characters (0 disables streaming). */
    public ScriptedModelGateway streamInChunksOf(int chars) {
        this.streamChunkSize = chars;
        return this;
    }

    @Override
    public CompletionStage<ModelResponse> call(ModelRequest request, TokenListener listener) {
        requests.add(request);
        calls.incrementAndGet();
        return CompletableFuture.supplyAsync(() -> {
            ModelResponse r = script.apply(request);
            if (streamChunkSize > 0 && r.text() != null) {
                String t = r.text();
                for (int i = 0; i < t.length(); i += streamChunkSize) {
                    listener.onToken(t.substring(i, Math.min(t.length(), i + streamChunkSize)));
                }
            }
            return r.model() == null ? new ModelResponse(r.text(), r.toolCalls(), r.usage(), request.model()) : r;
        });
    }

    public int callCount() {
        return calls.get();
    }

    public List<ModelRequest> requests() {
        synchronized (requests) {
            return List.copyOf(requests);
        }
    }

    // ---- helpers for writing scripts ----

    /** Rough token count used by scripted responses: one token per four characters. */
    public static TokenUsage estimateUsage(ModelRequest request, String output) {
        long in = 0;
        for (ChatMessage m : request.messages()) in += (m.content() == null ? 0 : m.content().length()) / 4 + 1;
        return new TokenUsage(in, output == null ? 1 : output.length() / 4 + 1);
    }

    /** A text answer. Like a real model, it stops at the request's maximum reply size. */
    public static ModelResponse reply(ModelRequest request, String text) {
        int max = request.maxOutputTokens();
        if (text != null && max > 0 && text.length() / 4 + 1 > max) text = text.substring(0, Math.max(0, (max - 1) * 4));
        return new ModelResponse(text, List.of(), estimateUsage(request, text), request.model());
    }

    public static ModelResponse callTool(ModelRequest request, String reasoning, String tool, Object args) {
        String id = "call-" + (request.messages().size()) + "-" + tool;
        return new ModelResponse(reasoning, List.of(new ToolCallRequest(id, tool, Json.toJson(args))),
                estimateUsage(request, reasoning), request.model());
    }

    /** The last message in the request, or null. */
    public static ChatMessage last(ModelRequest request) {
        List<ChatMessage> ms = request.messages();
        return ms.isEmpty() ? null : ms.get(ms.size() - 1);
    }

    /** True once the conversation holds a result for the named tool, after the last user message. */
    public static boolean hasToolResult(ModelRequest request, String tool) {
        List<ChatMessage> ms = request.messages();
        for (int i = ms.size() - 1; i >= 0; i--) {
            ChatMessage m = ms.get(i);
            if (m.role() == Role.USER) return false;
            if (m.role() == Role.TOOL && tool.equals(m.toolName())) return true;
        }
        return false;
    }

    /** The content of the most recent result of the named tool, or null. */
    public static String toolResult(ModelRequest request, String tool) {
        List<ChatMessage> ms = request.messages();
        for (int i = ms.size() - 1; i >= 0; i--) {
            ChatMessage m = ms.get(i);
            if (m.role() == Role.TOOL && tool.equals(m.toolName())) return m.content();
        }
        return null;
    }

    /** The content of the last user message, or null. */
    public static String lastUserText(ModelRequest request) {
        List<ChatMessage> ms = request.messages();
        for (int i = ms.size() - 1; i >= 0; i--) {
            if (ms.get(i).role() == Role.USER) return ms.get(i).content();
        }
        return null;
    }
}
