package quickstart;

import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ModelGateway;
import com.provenmap.durableagents.model.ModelRequest;
import com.provenmap.durableagents.model.ModelResponse;
import com.provenmap.durableagents.model.Role;
import com.provenmap.durableagents.model.ScriptedModelGateway;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.provenmap.durableagents.model.ScriptedModelGateway.callTool;
import static com.provenmap.durableagents.model.ScriptedModelGateway.hasToolResult;
import static com.provenmap.durableagents.model.ScriptedModelGateway.lastUserText;
import static com.provenmap.durableagents.model.ScriptedModelGateway.reply;
import static com.provenmap.durableagents.model.ScriptedModelGateway.toolResult;

/** Stands in for a real model: it answers from code, so the tutorial needs no API key. */
final class ScriptedModel {

    private static final Pattern ORDER = Pattern.compile("R-\\d+");

    static ModelGateway gateway() {
        return new ScriptedModelGateway(ScriptedModel::answer);
    }

    private static ModelResponse answer(ModelRequest request) {
        if (request.outputSchema() != null) return classify(request);
        String question = lastUserText(request);
        Matcher order = ORDER.matcher(question);
        if (order.find()) {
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

    private static ModelResponse classify(ModelRequest request) {
        boolean damaged = lastUserText(request).contains("broken");
        return reply(request, Json.write(Json.object()
                .put("category", damaged ? "damaged" : "changed_mind").put("refundable", damaged)));
    }
}
