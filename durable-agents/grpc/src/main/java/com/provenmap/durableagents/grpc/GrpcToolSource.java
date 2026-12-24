package com.provenmap.durableagents.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.provenmap.durableagents.grpc.v1.InvokeToolRequest;
import com.provenmap.durableagents.grpc.v1.InvokeToolResponse;
import com.provenmap.durableagents.grpc.v1.ListToolsRequest;
import com.provenmap.durableagents.grpc.v1.ListToolsResponse;
import com.provenmap.durableagents.grpc.v1.ToolDefinition;
import com.provenmap.durableagents.grpc.v1.ToolError;
import com.provenmap.durableagents.grpc.v1.ToolServiceGrpc;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.tool.Tool;
import com.provenmap.durableagents.tool.ToolDescriptor;
import com.provenmap.durableagents.tool.ToolException;
import com.provenmap.durableagents.tool.ToolInvocation;
import com.provenmap.durableagents.tool.ToolRegistry;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/**
 * Offers the tools of a gRPC {@code durableagents.tool.v1.ToolService} to agents and workflows. The service can be
 * written in any language; see {@code tool_service.proto}.
 *
 * <pre>{@code
 * GrpcToolSource pricing = GrpcToolSource.plaintext("localhost", 50051);
 * pricing.registerAll(registry, "pricing_").toCompletableFuture().join();
 * }</pre>
 */
public final class GrpcToolSource implements AutoCloseable {

    private static final Set<Status.Code> TRANSIENT = Set.of(Status.Code.UNAVAILABLE, Status.Code.DEADLINE_EXCEEDED,
            Status.Code.RESOURCE_EXHAUSTED, Status.Code.ABORTED);

    private final ManagedChannel channel;
    private final ToolServiceGrpc.ToolServiceFutureStub stub;
    private final Duration callTimeout;

    public GrpcToolSource(ManagedChannel channel, Duration callTimeout) {
        this.channel = channel;
        this.stub = ToolServiceGrpc.newFutureStub(channel);
        this.callTimeout = callTimeout;
    }

    /** A connection without TLS, for services on the same host or a private network. */
    public static GrpcToolSource plaintext(String host, int port) {
        return new GrpcToolSource(ManagedChannelBuilder.forAddress(host, port).usePlaintext().build(), Duration.ofSeconds(30));
    }

    public CompletionStage<List<ToolDefinition>> listTools() {
        return toStage(stub.withDeadlineAfter(callTimeout.toMillis(), TimeUnit.MILLISECONDS)
                .listTools(ListToolsRequest.getDefaultInstance())).thenApply(ListToolsResponse::getToolsList);
    }

    /** Registers every tool of the service, named {@code prefix + name}. */
    public CompletionStage<List<Tool>> registerAll(ToolRegistry registry, String prefix) {
        return listTools().thenApply(defs -> {
            List<Tool> out = new ArrayList<>();
            for (ToolDefinition d : defs) {
                Tool t = wrap(d, prefix);
                registry.register(t);
                out.add(t);
            }
            return out;
        });
    }

    Tool wrap(ToolDefinition d, String prefix) {
        String name = (prefix == null ? "" : prefix) + d.getName();
        ToolDescriptor descriptor = new ToolDescriptor(name, d.getDescription(),
                d.getInputSchemaJson().isBlank() ? Json.object().put("type", "object") : Json.parse(d.getInputSchemaJson()),
                d.getOutputSchemaJson().isBlank() ? null : Json.parse(d.getOutputSchemaJson()),
                d.getReadOnly(), d.getIdempotent(), d.getScope().isBlank() ? null : d.getScope());
        String remoteName = d.getName();
        return new Tool() {
            @Override
            public ToolDescriptor descriptor() {
                return descriptor;
            }

            @Override
            public CompletionStage<JsonNode> invoke(ToolInvocation inv) {
                InvokeToolRequest.Builder req = InvokeToolRequest.newBuilder().setName(remoteName)
                        .setArgumentsJson(Json.write(inv.arguments() == null ? Json.object() : inv.arguments()));
                if (inv.idempotencyKey() != null) req.setIdempotencyKey(inv.idempotencyKey());
                if (inv.caller() != null) req.setCaller(inv.caller());
                if (inv.subjectId() != null) req.setSubjectId(inv.subjectId());
                return toStage(stub.withDeadlineAfter(callTimeout.toMillis(), TimeUnit.MILLISECONDS).invokeTool(req.build()))
                        .handle((resp, err) -> {
                            if (err != null) throw mapError(err);
                            return result(resp);
                        });
            }
        };
    }

    static JsonNode result(InvokeToolResponse resp) {
        if (resp.hasError()) {
            ToolError e = resp.getError();
            ToolException.Kind kind = switch (e.getKind()) {
                case REJECTED -> ToolException.Kind.REJECTED;
                case TRANSIENT -> ToolException.Kind.TRANSIENT;
                default -> ToolException.Kind.FATAL;
            };
            throw new ToolException(kind, e.getMessage());
        }
        return resp.getResultJson().isBlank() ? Json.object() : Json.parse(resp.getResultJson());
    }

    static RuntimeException mapError(Throwable err) {
        Throwable e = err instanceof java.util.concurrent.CompletionException && err.getCause() != null ? err.getCause() : err;
        if (e instanceof ToolException te) return te;
        if (e instanceof StatusRuntimeException sre) {
            Status.Code code = sre.getStatus().getCode();
            if (TRANSIENT.contains(code)) return new ToolException(ToolException.Kind.TRANSIENT, "gRPC " + code, e);
            if (code == Status.Code.INVALID_ARGUMENT || code == Status.Code.FAILED_PRECONDITION
                    || code == Status.Code.PERMISSION_DENIED || code == Status.Code.NOT_FOUND) {
                return new ToolException(ToolException.Kind.REJECTED, "gRPC " + code + ": " + sre.getStatus().getDescription(), e);
            }
            return new ToolException(ToolException.Kind.FATAL, "gRPC " + code, e);
        }
        return new ToolException(ToolException.Kind.TRANSIENT, String.valueOf(e.getMessage()), e);
    }

    private static <T> CompletableFuture<T> toStage(ListenableFuture<T> lf) {
        CompletableFuture<T> f = new CompletableFuture<>();
        Futures.addCallback(lf, new FutureCallback<>() {
            @Override
            public void onSuccess(T result) {
                f.complete(result);
            }

            @Override
            public void onFailure(Throwable t) {
                f.completeExceptionally(t);
            }
        }, MoreExecutors.directExecutor());
        return f;
    }

    @Override
    public void close() {
        channel.shutdown();
        try {
            channel.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
