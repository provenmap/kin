package com.provenmap.durableagents.skill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.provenmap.durableagents.approval.ApprovalRule;
import com.provenmap.durableagents.json.Json;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Reads a skill from a folder in the layout of Claude's Agent Skills: a {@code SKILL.md} file whose YAML front matter
 * names the skill, followed by the instructions, and other files beside it that the model can read with
 * {@code read_skill_resource}.
 *
 * <pre>
 * refund-handling/
 *   SKILL.md
 *   reference/refund-rules.md
 *   tests/large-refunds.json      (scenarios for {@link SkillTestKit}; not a resource)
 * </pre>
 *
 * <pre>
 * ---
 * name: refund-handling            # or id
 * version: "3"                     # default "1"
 * description: Refund rules and the refund tools
 * loading: on-demand               # or always (the default)
 * requires: [order-lookup]
 * settings:
 *   maxAmount: { type: number, default: 80, description: Largest refund without finance }
 * tools:
 *   - lookup_order
 *   - name: issue_refund
 *     approval: above              # never, always, above or propose-only
 *     condition: args.amount > settings.maxAmount
 *     role: finance
 *     timeout: PT4H
 *     escalateTo: finance-leads
 * ---
 * Refund only delivered orders. Refunds above {{settings.maxAmount}} need finance.
 * </pre>
 *
 * <p>Only text is read. Scripts and other programs in the folder are never run and are not offered as resources;
 * {@link Read#skipped()} lists them. Keys this library does not use, such as {@code license} or
 * {@code allowed-tools}, are ignored. Tools are named, not defined: each must be registered by the application, and
 * hooks still come from code ({@link Skill.Builder#hook}). The front matter is checked when it is read and every
 * problem is reported at once.
 */
public final class SkillFolder {

    /** Files with these endings are read as resources; anything else is skipped. */
    public static final Set<String> TEXT = Set.of("md", "markdown", "txt", "json", "yaml", "yml", "csv", "tsv", "xml",
            "html", "htm", "sql", "graphql", "proto");

    static final long MAX_FILE = 256 * 1024;
    static final long MAX_TOTAL = 2 * 1024 * 1024;
    static final int MAX_FILES = 200;
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    /** A skill read from a folder, and the files that were left out and why. */
    public record Read(Skill skill, Path folder, List<String> skipped) {}

    /** The front matter or folder is not a valid skill. */
    public static final class InvalidSkillException extends RuntimeException {
        private final List<String> problems;

        public InvalidSkillException(Path folder, List<String> problems) {
            super("Skill folder " + folder + " is not valid: " + String.join("; ", problems));
            this.problems = List.copyOf(problems);
        }

        public List<String> problems() {
            return problems;
        }
    }

    private SkillFolder() {}

    /** Reads the skill in {@code folder}. */
    public static Skill read(Path folder) {
        return readWithReport(folder).skill();
    }

    /** Reads the skill in {@code folder}, saying which files were skipped. */
    public static Read readWithReport(Path folder) {
        Path skillMd = folder.resolve("SKILL.md");
        if (!Files.isRegularFile(skillMd)) {
            throw new InvalidSkillException(folder, List.of("there is no SKILL.md"));
        }
        String text = text(skillMd);
        if (text == null) throw new InvalidSkillException(folder, List.of("SKILL.md is not UTF-8 text"));
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        List<String> problems = new ArrayList<>();
        JsonNode front = Json.object();
        String body = text;
        String normalised = text.replace("\r\n", "\n");
        if (normalised.startsWith("---\n")) {
            int end = normalised.indexOf("\n---", 4);
            if (end < 0) {
                problems.add("the front matter has no closing ---");
            } else {
                String yaml = normalised.substring(4, end);
                int bodyStart = normalised.indexOf('\n', end + 4);
                body = bodyStart < 0 ? "" : normalised.substring(bodyStart + 1);
                try {
                    JsonNode n = YAML.readTree(yaml);
                    if (n != null && n.isObject()) front = n;
                    else if (n != null && !n.isMissingNode() && !n.isNull()) problems.add("the front matter is not a map");
                } catch (IOException e) {
                    problems.add("the front matter is not valid YAML: " + firstLine(e.getMessage()));
                }
            }
        } else {
            problems.add("SKILL.md must start with front matter between --- lines");
        }
        String id = textOf(front, "id", textOf(front, "name", null));
        if (id == null || id.isBlank()) problems.add("the front matter needs a name (or id)");
        else if (!id.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) problems.add("name " + id + " may use letters, digits, . _ and - only");
        String version = textOf(front, "version", "1");
        Skill.Builder b = Skill.builder(id == null || id.isBlank() ? "invalid" : id, version);
        b.description(textOf(front, "description", ""));
        if (body.isBlank()) problems.add("SKILL.md has no instructions after the front matter");
        else b.instructions(body.strip());

        String loading = textOf(front, "loading", "always").toLowerCase(Locale.ROOT).replace('_', '-');
        switch (loading) {
            case "always" -> {}
            case "on-demand", "ondemand" -> b.onDemand();
            default -> problems.add("loading must be always or on-demand, not " + loading);
        }
        JsonNode req = front.path("requires");
        if (req.isTextual()) b.requires(req.asText());
        else if (req.isArray()) req.forEach(r -> b.requires(r.asText()));
        else if (!req.isMissingNode() && !req.isNull()) problems.add("requires must be a skill id or a list of them");

        settings(front.path("settings"), b, problems);
        if (front.has("settingsSchema")) {
            if (front.path("settingsSchema").isObject()) b.settingsSchema(front.get("settingsSchema"));
            else problems.add("settingsSchema must be a JSON Schema object");
        }
        tools(front.path("tools"), b, problems);

        List<String> skipped = new ArrayList<>();
        resources(folder, b, skipped, problems);
        if (!problems.isEmpty()) throw new InvalidSkillException(folder, problems);
        return new Read(b.build(), folder, skipped);
    }

    /** Reads every folder directly under {@code parent} that holds a {@code SKILL.md}, in name order. */
    public static List<Skill> readAll(Path parent) {
        List<Skill> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(parent)) {
            for (Path p : s.sorted().toList()) {
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(p.resolve("SKILL.md"))) {
                    out.add(read(p));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    /**
     * Reads a skill folder packed on the class path, such as {@code skills/refund-handling} in the application's
     * jar.
     */
    public static Skill fromClasspath(String folder) {
        return fromClasspath(folder, Thread.currentThread().getContextClassLoader());
    }

    public static Skill fromClasspath(String folder, ClassLoader loader) {
        String clean = folder.replaceAll("^/+|/+$", "");
        URL url = (loader == null ? SkillFolder.class.getClassLoader() : loader).getResource(clean + "/SKILL.md");
        if (url == null) throw new InvalidSkillException(Path.of(clean), List.of("there is no " + clean + "/SKILL.md on the class path"));
        try {
            URI uri = url.toURI();
            if ("jar".equals(uri.getScheme())) {
                FileSystem fs;
                try {
                    fs = FileSystems.getFileSystem(uri);
                } catch (FileSystemNotFoundException e) {
                    fs = FileSystems.newFileSystem(uri, Map.of());
                }
                return read(fs.provider().getPath(uri).getParent());
            }
            return read(Path.of(uri).getParent());
        } catch (URISyntaxException | IOException e) {
            throw new IllegalStateException("Cannot read skill folder " + clean + " from the class path", e);
        }
    }

    private static void settings(JsonNode s, Skill.Builder b, List<String> problems) {
        if (s.isMissingNode() || s.isNull()) return;
        if (!s.isObject()) {
            problems.add("settings must be a map of name to {type, default}");
            return;
        }
        ObjectNode schema = Json.object().put("type", "object");
        ObjectNode props = schema.putObject("properties");
        for (Iterator<Map.Entry<String, JsonNode>> it = s.fields(); it.hasNext(); ) {
            var e = it.next();
            JsonNode v = e.getValue();
            ObjectNode p = props.putObject(e.getKey());
            if (v.isObject()) {
                p.setAll((ObjectNode) v);
                if (!p.has("type")) {
                    if (p.has("default")) p.put("type", jsonType(p.get("default")));
                    else problems.add("setting " + e.getKey() + " needs a type or a default");
                }
            } else {
                // A bare value is the default, and its type is the setting's type.
                p.put("type", jsonType(v));
                p.set("default", v);
            }
            String type = p.path("type").asText();
            if (!Set.of("number", "integer", "string", "boolean", "array", "object").contains(type)) {
                problems.add("setting " + e.getKey() + " has an unknown type " + type);
            } else if (p.has("default") && !jsonType(p.get("default")).equals(type)
                    && !(type.equals("number") && p.get("default").isNumber())) {
                problems.add("setting " + e.getKey() + " is a " + type + " but its default is a " + jsonType(p.get("default")));
            }
        }
        b.settingsSchema(schema);
    }

    private static String jsonType(JsonNode v) {
        if (v.isIntegralNumber()) return "integer";
        if (v.isNumber()) return "number";
        if (v.isBoolean()) return "boolean";
        if (v.isArray()) return "array";
        if (v.isObject()) return "object";
        return "string";
    }

    private static void tools(JsonNode tools, Skill.Builder b, List<String> problems) {
        if (tools.isMissingNode() || tools.isNull()) return;
        if (!tools.isArray()) {
            problems.add("tools must be a list");
            return;
        }
        for (JsonNode t : tools) {
            if (t.isTextual()) {
                b.tool(t.asText());
                continue;
            }
            String name = textOf(t, "name", null);
            if (name == null) {
                problems.add("a tool needs a name");
                continue;
            }
            String approval = textOf(t, "approval", "never").toLowerCase(Locale.ROOT).replace('_', '-');
            String role = textOf(t, "role", null);
            String condition = textOf(t, "condition", null);
            ApprovalRule rule;
            switch (approval) {
                case "never" -> rule = ApprovalRule.never();
                case "always" -> rule = ApprovalRule.always(role);
                case "above", "above-limit", "ask-above-limit" -> {
                    if (condition == null) problems.add("tool " + name + " asks above a limit but has no condition");
                    rule = ApprovalRule.above(condition, role);
                }
                case "propose-only", "propose" -> rule = ApprovalRule.proposeOnly(role);
                default -> {
                    problems.add("tool " + name + ": approval must be never, always, above or propose-only, not " + approval);
                    continue;
                }
            }
            if (!approval.equals("never") && role == null) problems.add("tool " + name + " asks for approval but names no role");
            if (t.has("timeout")) {
                try {
                    rule = rule.withTimeout(Duration.parse(t.get("timeout").asText()), textOf(t, "escalateTo", null));
                } catch (RuntimeException e) {
                    problems.add("tool " + name + ": timeout must be an ISO-8601 duration such as PT4H");
                }
            }
            b.tool(name, rule);
        }
    }

    private static void resources(Path folder, Skill.Builder b, List<String> skipped, List<String> problems) {
        Path root;
        try {
            root = folder.toRealPath();
        } catch (IOException | UnsupportedOperationException e) {
            root = folder.toAbsolutePath().normalize();
        }
        long total = 0;
        int count = 0;
        Map<String, Path> found = new TreeMap<>();
        try (Stream<Path> s = Files.walk(folder)) {
            for (Path p : s.toList()) {
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) continue;
                String rel = folder.relativize(p).toString().replace('\\', '/');
                if (rel.equals("SKILL.md")) continue;
                if (rel.startsWith("tests/")) continue; // scenarios for the test kit
                if (rel.startsWith(".") || rel.contains("/.")) continue;
                found.put(rel, p);
            }
        } catch (IOException e) {
            problems.add("cannot list the folder: " + e.getMessage());
            return;
        }
        for (var e : found.entrySet()) {
            String rel = e.getKey();
            Path p = e.getValue();
            if (Files.isSymbolicLink(p)) {
                try {
                    if (!p.toRealPath().startsWith(root)) {
                        skipped.add(rel + ": a link to outside the folder");
                        continue;
                    }
                } catch (IOException | UnsupportedOperationException x) {
                    skipped.add(rel + ": a link that cannot be followed");
                    continue;
                }
            }
            int dot = rel.lastIndexOf('.');
            String ext = dot < 0 ? "" : rel.substring(dot + 1).toLowerCase(Locale.ROOT);
            if (!TEXT.contains(ext)) {
                skipped.add(rel + ": not a text file this library reads; scripts are never run");
                continue;
            }
            long size;
            try {
                size = Files.size(p);
            } catch (IOException x) {
                skipped.add(rel + ": cannot be read");
                continue;
            }
            if (size > MAX_FILE) {
                skipped.add(rel + ": larger than " + (MAX_FILE / 1024) + " KiB");
                continue;
            }
            if (count >= MAX_FILES || total + size > MAX_TOTAL) {
                skipped.add(rel + ": the folder's resources are over " + MAX_FILES + " files or " + (MAX_TOTAL / 1024 / 1024) + " MiB");
                continue;
            }
            String t = text(p);
            if (t == null) {
                skipped.add(rel + ": not UTF-8 text");
                continue;
            }
            b.resource(rel, t);
            total += size;
            count++;
        }
    }

    private static String text(Path p) {
        try {
            byte[] bytes = Files.readAllBytes(p);
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String textOf(JsonNode n, String field, String dflt) {
        JsonNode v = n.path(field);
        return v.isMissingNode() || v.isNull() ? dflt : v.asText();
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }
}
