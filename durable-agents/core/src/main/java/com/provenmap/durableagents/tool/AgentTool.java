package com.provenmap.durableagents.tool;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Publishes a Java method as a tool. Register the object that holds it with
 * {@link ToolRegistry#registerAnnotated(Object)}.
 *
 * <p>Parameters become the tool's arguments. A method with one record parameter uses the record's
 * components as arguments. Parameters annotated with {@link com.provenmap.durableagents.json.Description} carry that
 * description into the schema. A parameter of type {@link ToolInvocation} receives the invocation
 * (idempotency key, caller, subject) and is not shown to the model.
 * The method may return any JSON-serialisable value or a {@link java.util.concurrent.CompletionStage} of one.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface AgentTool {
    /** Tool name; defaults to the method name in snake_case. */
    String name() default "";

    String description();

    boolean readOnly() default false;

    boolean idempotent() default false;

    /** Permission scope a caller needs; empty for none. */
    String scope() default "";
}
