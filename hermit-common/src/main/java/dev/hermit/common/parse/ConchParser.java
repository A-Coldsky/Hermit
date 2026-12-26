package dev.hermit.common.parse;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.events.AliasEvent;
import org.yaml.snakeyaml.events.Event;
import org.yaml.snakeyaml.events.NodeEvent;

import dev.hermit.common.mcp.McpAddresses;
import dev.hermit.common.model.Action;
import dev.hermit.common.model.AliveCheck;
import dev.hermit.common.model.Auth;
import dev.hermit.common.model.AuthExport;
import dev.hermit.common.model.ConfigField;
import dev.hermit.common.model.CredentialField;
import dev.hermit.common.model.Example;
import dev.hermit.common.model.GroupDef;
import dev.hermit.common.model.HttpMethod;
import dev.hermit.common.model.McpAuth;
import dev.hermit.common.model.McpHints;
import dev.hermit.common.model.McpServerInfo;
import dev.hermit.common.model.McpSnapshot;
import dev.hermit.common.model.McpTool;
import dev.hermit.common.model.McpUpstream;
import dev.hermit.common.model.ParamSpec;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.model.Step;
import dev.hermit.common.model.ToolFilter;
import dev.hermit.common.version.SemVer;

public final class ConchParser {

    private static final Set<String> TOP_LEVEL = Set.of(
            "conch", "connector", "version", "driver", "min_crab_version", "min_agent_version",
            "base_url", "title", "description", "owner", "tags", "changelog", "credentials",
            "config", "auth", "actions", "health_check", "upstream", "tools", "snapshot", "scripts", "groups");
    private static final Set<String> FIELD_TYPES = Set.of("text", "secret", "select", "url");
    private static final Set<String> CREDENTIAL_KEYS = Set.of("type", "label", "required", "description", "options");
    private static final Set<String> CONFIG_KEYS = Set.of(
            "type", "label", "required", "description", "options", "default");
    // confirm 留在这里，是为了让 mcpTool 给出「已删除」的专门提示，而不是「未知字段」。
    private static final Set<String> ACTION_KEYS = Set.of(
            "title", "description", "method", "input", "output", "steps", "idempotent",
            "examples", "notes", "related", "mcp", "tool", "input_schema", "output_schema",
            "upstream_annotations", "schema_sha256", "confirm", "group", "manual");
    private static final Set<String> GROUP_KEYS = Set.of("title", "description", "children");
    private static final Set<String> PARAM_KEYS = Set.of(
            "type", "description", "default", "enum", "minimum", "maximum", "items", "required");
    private static final Set<String> AUTH_KEYS = Set.of(
            "steps", "alive_check", "cookies", "concurrent_reads", "origins", "expired_when",
            "use", "min_version", "exports", "allow_hosts", "exchange");
    private static final Set<String> SHARED_AUTH_KEYS = Set.of(
            "use", "min_version", "exports", "allow_hosts", "exchange");
    private static final Set<String> EXPORT_KEYS = Set.of("description");
    private static final Set<String> ALIVE_KEYS = Set.of("request", "expect_not_redirect", "expect");
    private static final Set<String> MCP_KEYS = Set.of("expose", "read_only", "destructive", "console_confirm");
    private static final Set<String> EXAMPLE_KEYS = Set.of("input", "output");
    private static final Set<String> UPSTREAM_KEYS = Set.of(
            "url", "transport", "auth", "headers", "timeout_ms", "allowed_hosts");
    private static final Set<String> MCP_AUTH_HEADERS = Set.of("type");
    private static final Set<String> MCP_AUTH_OAUTH = Set.of(
            "type", "scopes", "client_id", "authorization_endpoint", "token_endpoint");
    private static final Set<String> TOOL_FILTER_KEYS = Set.of("include", "exclude");
    private static final Set<String> SNAPSHOT_KEYS = Set.of(
            "fetched_at", "protocol_version", "server", "tools_sha256");
    private static final Set<String> SERVER_KEYS = Set.of("name", "version");

    private static final YAMLMapper YAML = buildMapper();

    private ConchParser() {
    }

    public static ConchDoc parse(String yaml) {
        if (yaml == null) {
            throw new ConchParseException("", "YAML 为空");
        }
        JsonNode root;
        try {
            root = YAML.readTree(yaml);
        } catch (JsonProcessingException ex) {
            throw parseFailure(ex);
        }
        if (root == null || root.isNull() || root.isMissingNode()) {
            throw new ConchParseException("", "YAML 为空");
        }
        if (!root.isObject()) {
            throw new ConchParseException("", "规则包文档必须是映射");
        }
        if (!legacyAnchors(root)) {
            rejectAnchorsAndAliases(yaml);
        }
        return parseDoc((ObjectNode) root);
    }

    private static ConchDoc parseDoc(ObjectNode node) {
        rejectUnknown(node, "", TOP_LEVEL);
        String conch = resolveAlias(node, "conch", "connector");
        String versionText = requiredText(node, "version");
        String minText = resolveAlias(node, "min_crab_version", "min_agent_version");
        SemVer version = semver(versionText, "version");
        SemVer minCrabVersion = semver(minText, "min_crab_version");
        String driver = text(node.get("driver"), "driver");
        String baseUrl = text(node.get("base_url"), "base_url");
        String title = text(node.get("title"), "title");
        String description = text(node.get("description"), "description");
        String owner = text(node.get("owner"), "owner");
        List<String> tags = stringList(node.get("tags"), "tags");
        String changelog = text(node.get("changelog"), "changelog");
        Map<String, CredentialField> credentials = credentials(node);
        Map<String, ConfigField> config = config(node);
        Auth auth = auth(node.get("auth"), "auth");
        Map<String, Action> actions = actions(node.get("actions"), "actions");
        List<Map<String, Object>> healthCheck = health(node.get("health_check"), "health_check");
        McpUpstream upstream = upstream(node.get("upstream"), "upstream");
        ToolFilter tools = toolFilter(node.get("tools"), "tools");
        McpSnapshot snapshot = snapshot(node.get("snapshot"), "snapshot");
        Map<String, String> scripts = scripts(node);
        boolean groupsDeclared = node.has("groups");
        Map<String, GroupDef> groups = groups(node.get("groups"), "groups", 0);
        return new ConchDoc(
                conch, version, driver, minCrabVersion, baseUrl, title, description, owner, tags,
                changelog, credentials, config, auth, actions, healthCheck, upstream, tools, snapshot,
                scripts, groups, groupsDeclared);
    }

    private static Map<String, GroupDef> groups(JsonNode node, String path, int depth) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new ConchParseException(path, "必须是映射");
        }
        LinkedHashMap<String, GroupDef> groups = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            String name = entry.getKey();
            if (name == null || name.isEmpty()) {
                throw new ConchParseException(path, "分组名不能为空");
            }
            String childPath = child(path, name);
            groups.put(name, group(name, entry.getValue(), childPath, depth));
        });
        return groups;
    }

    private static GroupDef group(String name, JsonNode node, String path, int depth) {
        ObjectNode obj = object(node, path);
        if (depth >= 1 && obj.has("children")) {
            throw new ConchParseException(child(path, "children"), "分组最多支持两层，子分组不能再包含 children");
        }
        rejectUnknown(obj, path, GROUP_KEYS);
        Map<String, GroupDef> children = depth == 0
                ? groups(obj.get("children"), child(path, "children"), depth + 1)
                : Map.of();
        return new GroupDef(
                name,
                text(obj.get("title"), child(path, "title")),
                text(obj.get("description"), child(path, "description")),
                children);
    }

    private static Map<String, String> scripts(ObjectNode node) {
        if (!node.has("scripts") || node.get("scripts").isNull()) {
            return Map.of();
        }
        JsonNode value = node.get("scripts");
        if (!value.isObject()) {
            throw new ConchParseException("scripts", "必须是映射");
        }
        LinkedHashMap<String, String> scripts = new LinkedHashMap<>();
        value.properties().forEach(entry -> {
            JsonNode source = entry.getValue();
            if (source == null || source.isNull() || !source.isTextual()) {
                throw new ConchParseException(scriptKeyPath(entry.getKey()), "必须是字符串");
            }
            scripts.put(entry.getKey(), source.textValue());
        });
        return scripts;
    }

    private static String scriptKeyPath(String name) {
        if (name != null && name.length() <= 64 && scriptKey(name)) {
            return "scripts." + name;
        }
        return "scripts";
    }

    private static boolean scriptKey(String name) {
        if (name.isEmpty()) {
            return false;
        }
        char first = name.charAt(0);
        if (first != '_' && !Character.isLetter(first)) {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            char current = name.charAt(i);
            if (current != '_' && !Character.isLetter(current) && !Character.isDigit(current)) {
                return false;
            }
        }
        return true;
    }

    private static String resolveAlias(ObjectNode node, String canonical, String alias) {
        String primary = text(node.get(canonical), canonical);
        String secondary = text(node.get(alias), alias);
        if (primary != null && secondary != null && !primary.equals(secondary)) {
            throw new ConchParseException(canonical, canonical + " 与 " + alias + " 的值不一致");
        }
        if (primary != null) {
            return primary;
        }
        if (secondary != null) {
            return secondary;
        }
        throw new ConchParseException(canonical, "缺少 " + canonical);
    }

    private static String requiredText(ObjectNode node, String key) {
        String value = text(node.get(key), key);
        if (value == null) {
            throw new ConchParseException(key, "缺少 " + key);
        }
        return value;
    }

    private static SemVer semver(String text, String path) {
        try {
            return SemVer.parse(text);
        } catch (IllegalArgumentException ex) {
            throw new ConchParseException(path, ex.getMessage());
        }
    }

    private static Map<String, CredentialField> credentials(ObjectNode node) {
        if (!node.has("credentials")) {
            return null;
        }
        JsonNode value = node.get("credentials");
        if (value == null || value.isNull() || !value.isObject()) {
            throw new ConchParseException("credentials", "必须是映射");
        }
        LinkedHashMap<String, CredentialField> fields = new LinkedHashMap<>();
        value.properties().forEach(entry -> {
            String path = "credentials." + entry.getKey();
            fields.put(entry.getKey(), credentialField(entry.getValue(), path));
        });
        return fields;
    }

    private static CredentialField credentialField(JsonNode node, String path) {
        ObjectNode obj = object(node, path);
        rejectUnknown(obj, path, CREDENTIAL_KEYS);
        return new CredentialField(
                fieldType(obj, path),
                text(obj.get("label"), child(path, "label")),
                bool(obj.get("required"), child(path, "required"), false),
                text(obj.get("description"), child(path, "description")),
                options(obj.get("options"), child(path, "options")));
    }

    private static Map<String, ConfigField> config(ObjectNode node) {
        if (!node.has("config") || node.get("config").isNull()) {
            return Map.of();
        }
        JsonNode value = node.get("config");
        if (!value.isObject()) {
            throw new ConchParseException("config", "必须是映射");
        }
        LinkedHashMap<String, ConfigField> fields = new LinkedHashMap<>();
        value.properties().forEach(entry -> {
            String path = "config." + entry.getKey();
            fields.put(entry.getKey(), configField(entry.getValue(), path));
        });
        return fields;
    }

    private static ConfigField configField(JsonNode node, String path) {
        ObjectNode obj = object(node, path);
        rejectUnknown(obj, path, CONFIG_KEYS);
        Object defaultValue = obj.has("default") ? toTree(obj.get("default"), child(path, "default")) : null;
        return new ConfigField(
                fieldType(obj, path),
                text(obj.get("label"), child(path, "label")),
                bool(obj.get("required"), child(path, "required"), false),
                text(obj.get("description"), child(path, "description")),
                options(obj.get("options"), child(path, "options")),
                defaultValue);
    }

    private static String fieldType(ObjectNode obj, String path) {
        String type = text(obj.get("type"), child(path, "type"));
        if (type == null || !FIELD_TYPES.contains(type)) {
            throw new ConchParseException(child(path, "type"), "type 只允许 text、secret、select、url");
        }
        return type;
    }

    private static Auth auth(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        ObjectNode obj = object(node, path);
        rejectUnknown(obj, path, AUTH_KEYS);
        List<Step> steps = steps(obj.get("steps"), child(path, "steps"));
        AliveCheck alive = alive(obj.get("alive_check"), child(path, "alive_check"));
        Map<String, String> cookies = cookieAliases(obj.get("cookies"), child(path, "cookies"));
        boolean concurrentReads = bool(obj.get("concurrent_reads"), child(path, "concurrent_reads"), false);
        boolean originsDeclared = obj.has("origins");
        List<String> origins = stringList(obj.get("origins"), child(path, "origins"));
        boolean expiredWhenDeclared = obj.has("expired_when");
        List<Map<String, Object>> expiredWhen = expiredWhen(obj.get("expired_when"), child(path, "expired_when"));
        String use = text(obj.get("use"), child(path, "use"));
        String minVersion = text(obj.get("min_version"), child(path, "min_version"));
        Map<String, AuthExport> exports = exports(obj.get("exports"), child(path, "exports"));
        List<String> allowHosts = stringList(obj.get("allow_hosts"), child(path, "allow_hosts"));
        List<Step> exchange = steps(obj.get("exchange"), child(path, "exchange"));
        boolean sharedDeclared = SHARED_AUTH_KEYS.stream().anyMatch(obj::has);
        return new Auth(steps, alive, cookies, concurrentReads, origins, originsDeclared,
                expiredWhen, expiredWhenDeclared, use, minVersion, exports, allowHosts, exchange,
                sharedDeclared);
    }

    private static Map<String, AuthExport> exports(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new ConchParseException(path, "必须是映射");
        }
        LinkedHashMap<String, AuthExport> exports = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            String itemPath = child(path, entry.getKey());
            JsonNode value = entry.getValue();
            if (value == null || value.isNull() || (value.isTextual() && value.textValue().isEmpty())) {
                exports.put(entry.getKey(), new AuthExport(null));
                return;
            }
            ObjectNode item = object(value, itemPath);
            rejectUnknown(item, itemPath, EXPORT_KEYS);
            exports.put(entry.getKey(), new AuthExport(text(item.get("description"), child(itemPath, "description"))));
        });
        return exports;
    }

    private static List<Map<String, Object>> expiredWhen(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new ConchParseException(path, "必须是列表");
        }
        ArrayList<Map<String, Object>> rules = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode item = node.get(i);
            String itemPath = path + "[" + i + "]";
            if (item == null || !item.isObject()) {
                throw new ConchParseException(itemPath, "必须是映射");
            }
            rules.add(castMap(toTree(item, itemPath)));
        }
        return rules;
    }

    private static Map<String, String> cookieAliases(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new ConchParseException(path, "必须是映射");
        }
        LinkedHashMap<String, String> cookies = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            JsonNode value = entry.getValue();
            if (value == null || !value.isTextual()) {
                throw new ConchParseException(path + "." + entry.getKey(), "必须是字符串");
            }
            cookies.put(entry.getKey(), value.asText());
        });
        return cookies;
    }

    private static AliveCheck alive(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        ObjectNode obj = object(node, path);
        rejectUnknown(obj, path, ALIVE_KEYS);
        JsonNode request = obj.get("request");
        Map<String, Object> requestMap = Map.of();
        if (request != null && !request.isNull() && !request.isMissingNode()) {
            if (!request.isObject()) {
                throw new ConchParseException(child(path, "request"), "必须是映射");
            }
            requestMap = castMap(toTree(request, child(path, "request")));
        }
        String expect = text(obj.get("expect_not_redirect"), child(path, "expect_not_redirect"));
        boolean expectDeclared = obj.has("expect");
        JsonNode expectNode = obj.get("expect");
        Map<String, Object> expectMap = Map.of();
        if (expectNode != null && !expectNode.isNull() && !expectNode.isMissingNode()) {
            if (!expectNode.isObject()) {
                throw new ConchParseException(child(path, "expect"), "必须是映射");
            }
            expectMap = castMap(toTree(expectNode, child(path, "expect")));
        }
        return new AliveCheck(requestMap, expect, expectMap, expectDeclared);
    }

    private static Map<String, Action> actions(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new ConchParseException(path, "必须是映射");
        }
        LinkedHashMap<String, Action> actions = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            String childPath = path + "." + entry.getKey();
            actions.put(entry.getKey(), action(entry.getKey(), entry.getValue(), childPath));
        });
        return actions;
    }

    private static Action action(String name, JsonNode node, String path) {
        ObjectNode obj = object(node, path);
        rejectUnknown(obj, path, ACTION_KEYS);
        return new Action(
                name,
                text(obj.get("title"), child(path, "title")),
                text(obj.get("description"), child(path, "description")),
                method(obj.get("method"), child(path, "method")),
                params(obj.get("input"), child(path, "input")),
                output(obj.get("output"), child(path, "output")),
                steps(obj.get("steps"), child(path, "steps")),
                bool(obj.get("idempotent"), child(path, "idempotent"), false),
                examples(obj.get("examples"), child(path, "examples")),
                text(obj.get("notes"), child(path, "notes")),
                relatedNames(obj, path),
                mcp(obj.get("mcp"), child(path, "mcp")),
                mcpTool(obj, path),
                text(obj.get("group"), child(path, "group")),
                obj.has("group"),
                text(obj.get("manual"), child(path, "manual")),
                obj.has("manual"));
    }

    private static HttpMethod method(JsonNode node, String path) {
        String value = text(node, path);
        if (value == null) {
            return null;
        }
        if (!"GET".equals(value) && !"POST".equals(value)) {
            throw new ConchParseException(path, "method 只允许 GET 或 POST");
        }
        return HttpMethod.valueOf(value);
    }

    private static Map<String, ParamSpec> params(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new ConchParseException(path, "必须是映射");
        }
        LinkedHashMap<String, ParamSpec> params = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            String childPath = path + "." + entry.getKey();
            params.put(entry.getKey(), param(entry.getValue(), childPath));
        });
        return params;
    }

    private static ParamSpec param(JsonNode node, String path) {
        ObjectNode obj = object(node, path);
        rejectUnknown(obj, path, PARAM_KEYS);
        Object defaultValue = obj.has("default") ? toTree(obj.get("default"), child(path, "default")) : null;
        return new ParamSpec(
                text(obj.get("type"), child(path, "type")),
                text(obj.get("description"), child(path, "description")),
                defaultValue,
                enums(obj.get("enum"), child(path, "enum")),
                number(obj.get("minimum"), child(path, "minimum")),
                number(obj.get("maximum"), child(path, "maximum")),
                obj.has("items") ? toTree(obj.get("items"), child(path, "items")) : null,
                bool(obj.get("required"), child(path, "required"), false));
    }

    private static Map<String, Object> output(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new ConchParseException(path, "必须是映射");
        }
        return castMap(toTree(node, path));
    }

    private static List<Example> examples(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new ConchParseException(path, "必须是列表");
        }
        ArrayList<Example> examples = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            String childPath = path + "[" + i + "]";
            ObjectNode obj = object(node.get(i), childPath);
            rejectUnknown(obj, childPath, EXAMPLE_KEYS);
            Object input = obj.has("input") ? toTree(obj.get("input"), child(childPath, "input")) : null;
            Object output = obj.has("output") ? toTree(obj.get("output"), child(childPath, "output")) : null;
            examples.add(new Example(input, output));
        }
        return examples;
    }

    private static McpHints mcp(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return McpHints.defaults();
        }
        ObjectNode obj = object(node, path);
        rejectUnknown(obj, path, MCP_KEYS);
        boolean destructiveSpecified = obj.has("destructive") && !obj.get("destructive").isNull();
        boolean consoleConfirmDeclared = obj.has("console_confirm");
        return new McpHints(
                bool(obj.get("expose"), child(path, "expose"), true),
                bool(obj.get("read_only"), child(path, "read_only"), false),
                bool(obj.get("destructive"), child(path, "destructive"), false),
                destructiveSpecified,
                bool(obj.get("console_confirm"), child(path, "console_confirm"), false),
                consoleConfirmDeclared);
    }

    private static McpUpstream upstream(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        ObjectNode obj = object(node, path);
        rejectUnknown(obj, path, UPSTREAM_KEYS);
        String url = text(obj.get("url"), child(path, "url"));
        List<String> allowedHosts;
        if (obj.has("allowed_hosts")) {
            allowedHosts = stringList(obj.get("allowed_hosts"), child(path, "allowed_hosts"));
        } else {
            McpAddresses.ParseResult parsed = McpAddresses.parse(url);
            allowedHosts = parsed.ok() ? List.of(parsed.url().host()) : List.of();
        }
        return new McpUpstream(
                url,
                text(obj.get("transport"), child(path, "transport")),
                mcpAuth(obj.get("auth"), child(path, "auth")),
                headers(obj.get("headers"), child(path, "headers")),
                timeout(obj.get("timeout_ms"), child(path, "timeout_ms")),
                allowedHosts);
    }

    private static McpAuth mcpAuth(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        ObjectNode obj = object(node, path);
        String type = text(obj.get("type"), child(path, "type"));
        if ("headers".equals(type)) {
            rejectUnknown(obj, path, MCP_AUTH_HEADERS);
            return new McpAuth(type, List.of(), null, null, null);
        }
        rejectUnknown(obj, path, MCP_AUTH_OAUTH);
        if (!"oauth".equals(type)) {
            return new McpAuth(type, List.of(), null, null, null);
        }
        return new McpAuth(
                type,
                stringList(obj.get("scopes"), child(path, "scopes")),
                text(obj.get("client_id"), child(path, "client_id")),
                text(obj.get("authorization_endpoint"), child(path, "authorization_endpoint")),
                text(obj.get("token_endpoint"), child(path, "token_endpoint")));
    }

    private static Map<String, String> headers(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new ConchParseException(path, "必须是映射");
        }
        LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        node.properties().forEach(entry -> {
            String childPath = child(path, entry.getKey());
            if (entry.getValue() == null || !entry.getValue().isTextual()) {
                throw new ConchParseException(childPath, "必须是字符串");
            }
            headers.put(entry.getKey(), entry.getValue().textValue());
        });
        return headers;
    }

    private static Integer timeout(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new ConchParseException(path, "必须是整数");
        }
        return node.intValue();
    }

    private static ToolFilter toolFilter(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        ObjectNode obj = object(node, path);
        rejectUnknown(obj, path, TOOL_FILTER_KEYS);
        return new ToolFilter(
                stringList(obj.get("include"), child(path, "include")),
                stringList(obj.get("exclude"), child(path, "exclude")));
    }

    private static McpSnapshot snapshot(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        ObjectNode obj = object(node, path);
        rejectUnknown(obj, path, SNAPSHOT_KEYS);
        return new McpSnapshot(
                text(obj.get("fetched_at"), child(path, "fetched_at")),
                text(obj.get("protocol_version"), child(path, "protocol_version")),
                server(obj.get("server"), child(path, "server")),
                text(obj.get("tools_sha256"), child(path, "tools_sha256")));
    }

    private static McpServerInfo server(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        ObjectNode obj = object(node, path);
        rejectUnknown(obj, path, SERVER_KEYS);
        return new McpServerInfo(
                text(obj.get("name"), child(path, "name")),
                text(obj.get("version"), child(path, "version")));
    }

    /** MCP 转发包以前可以单独写 confirm。现在是否敏感只看 mcp.destructive。 */
    public static final String CONFIRM_REMOVED =
            "confirm 字段已删除。调用前需要用户同意的操作请写 mcp.destructive: true。";

    private static McpTool mcpTool(ObjectNode obj, String path) {
        if (obj.has("confirm")) {
            throw new ConchParseException(child(path, "confirm"), CONFIRM_REMOVED);
        }
        boolean present = obj.has("tool") || obj.has("input_schema") || obj.has("output_schema")
                || obj.has("upstream_annotations") || obj.has("schema_sha256");
        if (!present) {
            return null;
        }
        Map<String, Object> inputSchema = obj.has("input_schema")
                ? schemaMap(obj.get("input_schema"), child(path, "input_schema"))
                : null;
        Map<String, Object> outputSchema = obj.has("output_schema")
                ? schemaMap(obj.get("output_schema"), child(path, "output_schema"))
                : null;
        Map<String, Object> annotations = obj.has("upstream_annotations")
                ? schemaMap(obj.get("upstream_annotations"), child(path, "upstream_annotations"))
                : Map.of();
        return new McpTool(
                text(obj.get("tool"), child(path, "tool")),
                inputSchema,
                outputSchema,
                annotations,
                text(obj.get("schema_sha256"), child(path, "schema_sha256")));
    }

    private static Map<String, Object> schemaMap(JsonNode node, String path) {
        if (node == null || node.isNull()) {
            throw new ConchParseException(path, "必须是映射");
        }
        if (!node.isObject()) {
            throw new ConchParseException(path, "必须是映射");
        }
        return castMap(toTree(node, path));
    }

    private static List<Step> steps(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new ConchParseException(path, "必须是列表");
        }
        ArrayList<Step> steps = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            String childPath = path + "[" + i + "]";
            JsonNode item = node.get(i);
            if (item == null || !item.isObject() || item.size() != 1) {
                throw new ConchParseException(childPath, "步骤必须是只有一个键的映射");
            }
            Map.Entry<String, JsonNode> field = item.properties().iterator().next();
            JsonNode defNode = field.getValue();
            Map<String, Object> def;
            if (defNode == null || defNode.isNull() || defNode.isMissingNode()
                    || (defNode.isTextual() && defNode.textValue().isEmpty())) {
                def = Map.of();
            } else if (!defNode.isObject()) {
                throw new ConchParseException(childPath, "步骤内容必须是映射");
            } else {
                def = castMap(toTree(defNode, childPath));
            }
            steps.add(new Step(field.getKey(), def));
        }
        return steps;
    }

    private static List<Map<String, Object>> health(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new ConchParseException(path, "必须是列表");
        }
        ArrayList<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            String childPath = path + "[" + i + "]";
            if (!node.get(i).isObject()) {
                throw new ConchParseException(childPath, "必须是映射");
            }
            items.add(castMap(toTree(node.get(i), childPath)));
        }
        return items;
    }

    /**
     * 没有 related 键，或值是 null，返回 null。
     * 显式空列表返回空列表，不与省略混成同一种。
     */
    private static List<String> relatedNames(ObjectNode obj, String path) {
        if (!obj.has("related")) {
            return null;
        }
        JsonNode node = obj.get("related");
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        return stringList(node, child(path, "related"));
    }

    private static List<String> stringList(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new ConchParseException(path, "必须是列表");
        }
        ArrayList<String> values = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            String childPath = path + "[" + i + "]";
            if (!node.get(i).isTextual()) {
                throw new ConchParseException(childPath, "必须是字符串");
            }
            values.add(node.get(i).textValue());
        }
        return values;
    }

    private static List<String> options(JsonNode node, String path) {
        return stringList(node, path);
    }

    private static List<Object> enums(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new ConchParseException(path, "必须是列表");
        }
        ArrayList<Object> values = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode item = node.get(i);
            if (item.isObject() || item.isArray()) {
                throw new ConchParseException(path + "[" + i + "]", "enum 项必须是标量");
            }
            values.add(toTree(item, path + "[" + i + "]"));
        }
        return values;
    }

    private static Number number(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (!node.isNumber()) {
            throw new ConchParseException(path, "必须是数字");
        }
        return (Number) toTree(node, path);
    }

    private static Object toTree(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isObject()) {
            LinkedHashMap<String, Object> map = new LinkedHashMap<>();
            node.properties().forEach(entry ->
                    map.put(entry.getKey(), toTree(entry.getValue(), child(path, entry.getKey()))));
            return map;
        }
        if (node.isArray()) {
            ArrayList<Object> list = new ArrayList<>();
            for (int i = 0; i < node.size(); i++) {
                list.add(toTree(node.get(i), path + "[" + i + "]"));
            }
            return list;
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isIntegralNumber()) {
            if (!node.canConvertToLong()) {
                throw new ConchParseException(path, "数字超出范围");
            }
            long value = node.longValue();
            if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
                return (int) value;
            }
            return value;
        }
        if (node.isFloatingPointNumber()) {
            return node.doubleValue();
        }
        if (node.isTextual()) {
            return node.textValue();
        }
        throw new ConchParseException(path, "不支持的 YAML 节点");
    }

    private static void rejectUnknown(ObjectNode node, String path, Set<String> known) {
        node.fieldNames().forEachRemaining(name -> {
            if (!known.contains(name)) {
                throw new ConchParseException(child(path, name), "未知字段");
            }
        });
    }

    private static ObjectNode object(JsonNode node, String path) {
        if (node == null || !node.isObject()) {
            throw new ConchParseException(path, "必须是映射");
        }
        return (ObjectNode) node;
    }

    private static String text(JsonNode node, String path) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new ConchParseException(path, "必须是字符串");
        }
        return node.textValue();
    }

    private static boolean bool(JsonNode node, String path, boolean defaultValue) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return defaultValue;
        }
        if (!node.isBoolean()) {
            throw new ConchParseException(path, "必须是布尔值");
        }
        return node.booleanValue();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object tree) {
        return (Map<String, Object>) tree;
    }

    private static String child(String path, String key) {
        if (path == null || path.isEmpty()) {
            return key;
        }
        return path + "." + key;
    }

    /** 低于 1.18.0 的存量包照旧载入（别名不展开），不因新增的拒绝规则被拒载。 */
    private static boolean legacyAnchors(JsonNode root) {
        JsonNode min = root.get("min_crab_version");
        if (min == null || min.isNull()) {
            min = root.get("min_agent_version");
        }
        if (min == null || !min.isTextual()) {
            return false;
        }
        try {
            return SemVer.parse(min.asText().trim()).compareTo(SemVer.parse("1.18.0")) < 0;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private static void rejectAnchorsAndAliases(String yaml) {
        if (yaml.indexOf('&') < 0 && yaml.indexOf('*') < 0) {
            return;
        }
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(4 * 1024 * 1024);
        try {
            for (Event event : new Yaml(options).parse(new StringReader(yaml))) {
                if (event instanceof AliasEvent
                        || (event instanceof NodeEvent nodeEvent && nodeEvent.getAnchor() != null)) {
                    Mark mark = event.getStartMark();
                    int line = mark != null && mark.getLine() >= 0 ? mark.getLine() + 1 : 0;
                    String message = line > 0
                            ? "不支持 YAML 锚点和别名（第 " + line + " 行）"
                            : "不支持 YAML 锚点和别名";
                    throw new ConchParseException("", message);
                }
            }
        } catch (YAMLException ignored) {
            // YAML.readTree 已完成语法校验，这里仅补充检测锚点与别名。
        }
    }

    private static ConchParseException parseFailure(JsonProcessingException ex) {
        StreamConstraintsException constraint = findCause(ex, StreamConstraintsException.class);
        if (constraint != null) {
            String msg = constraint.getMessage();
            if (msg != null && msg.toLowerCase(Locale.ROOT).contains("nesting depth")) {
                return new ConchParseException("", "YAML 嵌套超过 1000 层");
            }
            return new ConchParseException("", "YAML 超过解析限制");
        }
        YAMLException yamlEx = findCause(ex, YAMLException.class);
        if (yamlEx != null && isCodePointLimit(yamlEx)) {
            return new ConchParseException("", "YAML 超过 4M 字符");
        }
        int line = lineOf(ex);
        if (line > 0) {
            return new ConchParseException("", "YAML 无法解析（第 " + line + " 行）");
        }
        return new ConchParseException("", "YAML 无法解析");
    }

    private static boolean isCodePointLimit(YAMLException ex) {
        Throwable current = ex;
        while (current != null) {
            String msg = current.getMessage();
            if (msg != null && msg.contains("code points") && msg.contains("exceeds the limit")) {
                return true;
            }
            Throwable next = current.getCause();
            current = next == current ? null : next;
        }
        return false;
    }

    private static <T extends Throwable> T findCause(Throwable failure, Class<T> type) {
        Throwable current = failure;
        while (current != null) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            Throwable next = current.getCause();
            current = next == current ? null : next;
        }
        return null;
    }

    // Jackson 的 location 停在上一个成功事件的结尾，行首 TAB 和更深的缩进会早一行。
    // problemMark 从 0 计。未闭合的 [ 在 SnakeYAML 2.5 里标在下一行，沿用这个标记。
    private static int lineOf(JsonProcessingException ex) {
        Mark mark = problemMark(ex);
        if (mark != null) {
            return mark.getLine() + 1;
        }
        if (ex.getLocation() == null) {
            return 0;
        }
        return ex.getLocation().getLineNr();
    }

    private static Mark problemMark(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof MarkedYAMLException marked) {
                Mark mark = marked.getProblemMark();
                if (mark != null && mark.getLine() >= 0) {
                    return mark;
                }
            }
            Throwable next = current.getCause();
            current = next == current ? null : next;
        }
        return null;
    }

    private static YAMLMapper buildMapper() {
        LoaderOptions options = new LoaderOptions();
        options.setCodePointLimit(4 * 1024 * 1024);
        YAMLFactory factory = YAMLFactory.builder().loaderOptions(options).build();
        return new YAMLMapper(factory);
    }
}
