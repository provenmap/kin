package com.provenmap.durableagents.telemetry;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleCounter;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;

import java.math.BigDecimal;

/**
 * OpenTelemetry traces and metrics for model calls, tool calls and workflow steps.
 * Uses {@link GlobalOpenTelemetry} unless one is given, so it is a no-op until the application
 * installs an OpenTelemetry SDK.
 */
public final class Telemetry {

    public static final AttributeKey<String> AGENT = AttributeKey.stringKey("durable_agents.agent");
    public static final AttributeKey<String> SESSION = AttributeKey.stringKey("durable_agents.session");
    public static final AttributeKey<String> MODEL = AttributeKey.stringKey("gen_ai.request.model");
    public static final AttributeKey<String> TOOL = AttributeKey.stringKey("durable_agents.tool");
    public static final AttributeKey<String> WORKFLOW = AttributeKey.stringKey("durable_agents.workflow");
    public static final AttributeKey<String> INSTANCE = AttributeKey.stringKey("durable_agents.workflow.instance");
    public static final AttributeKey<String> NODE = AttributeKey.stringKey("durable_agents.workflow.node");
    public static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("durable_agents.outcome");

    private final Tracer tracer;
    private final LongCounter tokens;
    private final DoubleCounter cost;
    private final DoubleHistogram modelLatency;
    private final DoubleHistogram toolLatency;
    private final DoubleHistogram stepLatency;

    public Telemetry() {
        this(GlobalOpenTelemetry.get());
    }

    public Telemetry(OpenTelemetry otel) {
        this.tracer = otel.getTracer("com.provenmap.durableagents");
        Meter meter = otel.getMeter("com.provenmap.durableagents");
        this.tokens = meter.counterBuilder("durable_agents.model.tokens").setDescription("Model tokens used").build();
        this.cost = meter.counterBuilder("durable_agents.model.cost").ofDoubles().setDescription("Model spend").build();
        this.modelLatency = meter.histogramBuilder("durable_agents.model.duration").setUnit("ms").build();
        this.toolLatency = meter.histogramBuilder("durable_agents.tool.duration").setUnit("ms").build();
        this.stepLatency = meter.histogramBuilder("durable_agents.workflow.step.duration").setUnit("ms").build();
    }

    public Span startModelCall(String agent, String session, String model) {
        return tracer.spanBuilder("model_call " + agent).setSpanKind(SpanKind.CLIENT)
                .setAttribute(AGENT, agent).setAttribute(SESSION, session).setAttribute(MODEL, model).startSpan();
    }

    public Span startToolCall(String caller, String tool) {
        return tracer.spanBuilder("tool_call " + tool).setSpanKind(SpanKind.CLIENT)
                .setAttribute(AGENT, caller).setAttribute(TOOL, tool).startSpan();
    }

    public Span startStep(String workflow, String instance, String node) {
        return tracer.spanBuilder("workflow_step " + node).setSpanKind(SpanKind.INTERNAL)
                .setAttribute(WORKFLOW, workflow).setAttribute(INSTANCE, instance).setAttribute(NODE, node).startSpan();
    }

    public void endModelCall(Span span, String agent, String model, long inTokens, long outTokens, BigDecimal spend,
                             long startedNanos, Throwable error) {
        Attributes attrs = Attributes.of(AGENT, agent, MODEL, model == null ? "" : model);
        tokens.add(inTokens + outTokens, attrs);
        if (spend != null) cost.add(spend.doubleValue(), attrs);
        modelLatency.record((System.nanoTime() - startedNanos) / 1e6, attrs);
        span.setAttribute("gen_ai.usage.input_tokens", inTokens);
        span.setAttribute("gen_ai.usage.output_tokens", outTokens);
        end(span, error);
    }

    public void endToolCall(Span span, String tool, long startedNanos, Throwable error) {
        toolLatency.record((System.nanoTime() - startedNanos) / 1e6,
                Attributes.of(TOOL, tool, OUTCOME, error == null ? "ok" : "error"));
        end(span, error);
    }

    public void endStep(Span span, String workflow, String node, long startedNanos, String outcome) {
        stepLatency.record((System.nanoTime() - startedNanos) / 1e6,
                Attributes.of(WORKFLOW, workflow, NODE, node, OUTCOME, outcome));
        span.setAttribute(OUTCOME, outcome);
        span.end();
    }

    private static void end(Span span, Throwable error) {
        if (error != null) {
            span.recordException(error);
            span.setStatus(StatusCode.ERROR, String.valueOf(error.getMessage()));
        }
        span.end();
    }
}
