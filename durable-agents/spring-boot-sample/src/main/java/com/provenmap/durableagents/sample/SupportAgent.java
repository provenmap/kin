package com.provenmap.durableagents.sample;

import com.provenmap.durableagents.agent.AgentDefinition;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ModelGateway;
import com.provenmap.durableagents.model.ModelRequest;
import com.provenmap.durableagents.model.ModelResponse;
import com.provenmap.durableagents.model.Role;
import com.provenmap.durableagents.model.ScriptedModelGateway;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.provenmap.durableagents.model.ScriptedModelGateway.callTool;
import static com.provenmap.durableagents.model.ScriptedModelGateway.hasToolResult;
import static com.provenmap.durableagents.model.ScriptedModelGateway.lastUserText;
import static com.provenmap.durableagents.model.ScriptedModelGateway.reply;
import static com.provenmap.durableagents.model.ScriptedModelGateway.toolResult;

@Configuration(proxyBeanMethods = false)
public class SupportAgent {

    /** An agent is a bean. It may use only the tools it lists. */
    @Bean
    AgentDefinition support(@Value("${sample.model}") String model) {
        return AgentDefinition.builder("support", "1")
                .prompt("support", "1", "You help customers with their orders. Look an order up before answering.")
                .model(model)
                .tool("lookup_order")
                .tool("issue_refund")
                .build();
    }

    /**
     * Stands in for a model, so the sample needs no API key. With another {@code sample.model}, there is no
     * {@code ModelGateway} bean and the starter finds the model by its name, such as {@code ollama:llama3.2}.
     */
    @Bean
    @ConditionalOnProperty(name = "sample.model", havingValue = "scripted")
    ModelGateway scriptedModel() {
        return new ScriptedModelGateway(SupportAgent::answer);
    }

    private static final Pattern ORDER = Pattern.compile("R-\\d+");

    private static ModelResponse answer(ModelRequest request) {
        String question = lastUserText(request);
        Matcher order = ORDER.matcher(question);
        if (order.find()) {
            if (question.toLowerCase().contains("refund")) {
                if (!hasToolResult(request, "issue_refund")) {
                    return callTool(request, "The customer wants a refund.", "issue_refund",
                            Map.of("orderId", order.group(), "amount", 45));
                }
                return reply(request, "Order " + order.group() + " is refunded.");
            }
            if (!hasToolResult(request, "lookup_order")) {
                return callTool(request, "I need the order.", "lookup_order", Map.of("orderId", order.group()));
            }
            var found = Json.parse(toolResult(request, "lookup_order"));
            return reply(request, "Order " + order.group() + " (" + found.path("item").asText() + ") is "
                    + found.path("status").asText() + ".");
        }
        // No order in this question: answer from the session's history, which the runtime sends with every call.
        String earlier = request.messages().stream().filter(m -> m.role() == Role.USER).map(m -> m.content())
                .filter(text -> ORDER.matcher(text).find()).reduce((first, last) -> last).orElse(null);
        if (earlier == null) return reply(request, "You have not asked about an order yet.");
        Matcher before = ORDER.matcher(earlier);
        before.find();
        return reply(request, "You asked about order " + before.group() + ".");
    }
}
