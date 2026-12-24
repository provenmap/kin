package com.provenmap.durableagents.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.grpc.v1.InvokeToolRequest;
import com.provenmap.durableagents.grpc.v1.InvokeToolResponse;
import com.provenmap.durableagents.grpc.v1.ListToolsRequest;
import com.provenmap.durableagents.grpc.v1.ListToolsResponse;
import com.provenmap.durableagents.grpc.v1.ToolDefinition;
import com.provenmap.durableagents.grpc.v1.ToolError;
import com.provenmap.durableagents.grpc.v1.ToolServiceGrpc;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.json.SchemaValidator;
import com.provenmap.durableagents.tool.Tool;
import com.provenmap.durableagents.tool.ToolDescriptor;
import com.provenmap.durableagents.tool.ToolException;
import com.provenmap.durableagents.tool.ToolInvocation;
import com.provenmap.durableagents.tool.ToolRegistry;
import io.grpc.stub.StreamObserver;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;

/**
 * Serves tools from a {@link ToolRegistry} as a gRPC {@code ToolService}, for Java services that want to offer their
 * tools to a Durable Agents runtime in another process. Services in other languages implement {@code tool_service.proto}.
 */
public final class ToolServiceImpl extends ToolServiceGrpc.ToolServiceImplBase {

    private final ToolRegistry tools;

    public ToolServiceImpl(ToolRegistry tools) {
        this.tools = tools;
    }

    @Override
    public void listTools(ListToolsRequest request, StreamObserver<ListToolsResponse> out) {
        ListToolsResponse.Builder b = ListToolsResponse.newBuilder();
        for (ToolDescriptor d : tools.descriptors()) {
            ToolDefinition.Builder t = ToolDefinition.newBuilder().setName(d.name())
                    .setDescription(d.description() == null ? "" : d.description())
                    .setInputSchemaJson(d.inputSchema() == null ? "{\"type\":\"object\"}" : Json.write(d.inputSchema()))
                    .setReadOnly(d.readOnly()).setIdempotent(d.idempotent());
            if (d.outputSchema() != null) t.setOutputSchemaJson(Json.write(d.outputSchema()));
            if (d.scope() != null) t.setScope(d.scope());
            b.addTools(t);
        }
        out.onNext(b.build());
        out.onCompleted();
    }

    @Override
    public void invokeTool(InvokeToolRequest request, StreamObserver<InvokeToolResponse> out) {
        Optional<Tool> tool = tools.get(request.getName());
        if (tool.isEmpty()) {
            reply(out, error(ToolError.Kind.REJECTED, "No tool named " + request.getName()));
            return;
        }
        JsonNode args;
        try {
            args = request.getArgumentsJson().isBlank() ? Json.object() : Json.parse(request.getArgumentsJson());
        } catch (RuntimeException e) {
            reply(out, error(ToolError.Kind.REJECTED, "Arguments are not JSON"));
            return;
        }
        ToolDescriptor d = tool.get().descriptor();
        List<String> problems = d.inputSchema() == null ? List.of() : SchemaValidator.validate(d.inputSchema(), args);
        if (!problems.isEmpty()) {
            reply(out, error(ToolError.Kind.REJECTED, "Invalid arguments: " + problems));
            return;
        }
        ToolInvocation inv = new ToolInvocation(request.getName(), args, emptyToNull(request.getIdempotencyKey()),
                emptyToNull(request.getCaller()), emptyToNull(request.getSubjectId()));
        try {
            tool.get().invoke(inv).whenComplete((r, err) -> {
                if (err == null) {
                    reply(out, InvokeToolResponse.newBuilder().setResultJson(Json.write(r == null ? Json.object() : r)).build());
                } else {
                    reply(out, fromThrowable(err));
                }
            });
        } catch (RuntimeException e) {
            reply(out, fromThrowable(e));
        }
    }

    private static InvokeToolResponse fromThrowable(Throwable err) {
        Throwable e = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
        if (e instanceof ToolException te) {
            ToolError.Kind k = switch (te.kind()) {
                case REJECTED -> ToolError.Kind.REJECTED;
                case TRANSIENT -> ToolError.Kind.TRANSIENT;
                case FATAL -> ToolError.Kind.FATAL;
            };
            return error(k, te.getMessage());
        }
        return error(ToolError.Kind.FATAL, "The tool failed");
    }

    private static InvokeToolResponse error(ToolError.Kind kind, String message) {
        return InvokeToolResponse.newBuilder().setError(ToolError.newBuilder().setKind(kind).setMessage(message)).build();
    }

    private static void reply(StreamObserver<InvokeToolResponse> out, InvokeToolResponse r) {
        out.onNext(r);
        out.onCompleted();
    }

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }
}
