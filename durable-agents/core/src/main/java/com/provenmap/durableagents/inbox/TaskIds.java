package com.provenmap.durableagents.inbox;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Human task ids say where a decision goes: {@code session:<entity>:<toolCallId>} or
 * {@code workflow:<instanceId>:<stepKey>}, with each part URL-encoded so ids may contain ':'.
 */
public final class TaskIds {

    public enum Target { SESSION, WORKFLOW }

    public record Parsed(Target target, String entity, String key) {}

    private TaskIds() {}

    public static String session(String sessionEntityId, String toolCallId) {
        return "session:" + enc(sessionEntityId) + ":" + enc(toolCallId);
    }

    public static String workflow(String instanceId, String stepKey) {
        return "workflow:" + enc(instanceId) + ":" + enc(stepKey);
    }

    public static Parsed parse(String taskId) {
        String[] parts = taskId == null ? new String[0] : taskId.split(":", -1);
        if (parts.length != 3) throw new IllegalArgumentException("Not a task id: " + taskId);
        Target t = switch (parts[0]) {
            case "session" -> Target.SESSION;
            case "workflow" -> Target.WORKFLOW;
            default -> throw new IllegalArgumentException("Not a task id: " + taskId);
        };
        return new Parsed(t, dec(parts[1]), dec(parts[2]));
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static String dec(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }
}
