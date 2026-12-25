package dev.hermit.crab.mcp;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.hermit.common.model.Action;
import dev.hermit.common.model.CapabilityGroups;
import dev.hermit.common.model.CapabilityKind;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.model.GroupDef;
import dev.hermit.common.model.ParamSpec;
import dev.hermit.crab.runtime.CapabilityHttp;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * 单个可检索能力（业务能力或内置 {@code hermit_dev} 工具）的不可变多字段词法视图。
 * 供 {@link CapabilityScorer} 打分以及 {@link CapabilitySearch} 生成展示行与收窄分面。
 */
final class SearchDocument {
    static final int SUMMARY_MAX_CODE_POINTS = 80;
    private static final int SCHEMA_MAX_DEPTH = 4;
    private static final int SCHEMA_MAX_FIELDS = 64;

    enum Field {
        NAME(3.5, 0.4),
        TITLE(3.2, 0.5),
        GROUP(2.0, 0.5),
        DESCRIPTION(1.6, 0.5),
        PARAMS_NOTES(1.0, 0.6),
        CONCH(0.6, 0.5);

        private final double weight;
        private final double b;

        Field(double weight, double b) {
            this.weight = weight;
            this.b = b;
        }

        double weight() {
            return weight;
        }

        double b() {
            return b;
        }
    }

    /** 搜索结果里每条最多列多少个参数名。 */
    static final int MAX_PARAMS = 30;

    private final String toolName;
    private final String actionName;
    private final String upstreamName;
    private final String conch;
    private final String conchTitle;
    private final String title;
    private final String summary;
    private final boolean readOnly;
    private final CapabilityKind kind;
    private final boolean consoleConfirm;
    private final String group;
    private final String groupTitle;
    private final String parentGroup;
    private final String parentGroupTitle;
    private final List<String> params;
    private final List<String> requiredParams;
    private final boolean paramsTruncated;
    private final String normalizedToolName;
    private final String normalizedActionName;
    private final String normalizedUpstreamName;
    private final EnumMap<Field, Map<String, Integer>> termFreqs;
    private final EnumMap<Field, Integer> fieldLengths;
    private final EnumMap<Field, String> normalizedFields;

    private SearchDocument(
            String toolName,
            String actionName,
            String upstreamName,
            String conch,
            String conchTitle,
            String title,
            String summary,
            boolean readOnly,
            CapabilityKind kind,
            boolean consoleConfirm,
            String group,
            String groupTitle,
            String parentGroup,
            String parentGroupTitle,
            Object inputProperties,
            Object inputRequired,
            EnumMap<Field, String> rawFields
    ) {
        this.toolName = toolName;
        this.actionName = actionName;
        this.upstreamName = upstreamName;
        this.conch = conch;
        this.conchTitle = conchTitle;
        this.title = title;
        this.summary = summary;
        this.readOnly = readOnly;
        this.kind = kind;
        this.consoleConfirm = consoleConfirm;
        this.group = group;
        this.groupTitle = groupTitle;
        this.parentGroup = parentGroup;
        this.parentGroupTitle = parentGroupTitle;
        ArrayList<String> names = new ArrayList<>();
        boolean more = false;
        if (inputProperties instanceof Map<?, ?> properties) {
            for (Object key : properties.keySet()) {
                if (names.size() == MAX_PARAMS) {
                    more = true;
                    break;
                }
                names.add(String.valueOf(key));
            }
        }
        ArrayList<String> required = new ArrayList<>();
        if (inputRequired instanceof Collection<?> list) {
            for (Object name : list) {
                // 只列已经出现在 params 里的，两处对得上。
                if (names.contains(String.valueOf(name))) {
                    required.add(String.valueOf(name));
                }
            }
        }
        this.params = List.copyOf(names);
        this.requiredParams = List.copyOf(required);
        this.paramsTruncated = more;
        this.normalizedToolName = SearchTokenizer.normalize(toolName);
        this.normalizedActionName = SearchTokenizer.normalize(actionName);
        this.normalizedUpstreamName = upstreamName == null ? null : SearchTokenizer.normalize(upstreamName);
        this.termFreqs = new EnumMap<>(Field.class);
        this.fieldLengths = new EnumMap<>(Field.class);
        this.normalizedFields = new EnumMap<>(Field.class);

        for (Field field : Field.values()) {
            String raw = rawFields.getOrDefault(field, "");
            String normalized = SearchTokenizer.normalize(raw);
            normalizedFields.put(field, normalized);
            List<String> tokens = SearchTokenizer.tokenizeText(raw);
            fieldLengths.put(field, tokens.size());
            if (tokens.isEmpty()) {
                termFreqs.put(field, Map.of());
            } else {
                HashMap<String, Integer> counts = new HashMap<>();
                for (String token : tokens) {
                    counts.merge(token, 1, Integer::sum);
                }
                termFreqs.put(field, Map.copyOf(counts));
            }
        }
    }

    static SearchDocument ofCapability(ConchDoc conch, Action action) {
        String toolName = conch.conch() + "__" + action.name();
        String upstreamName = action.tool() == null ? null : action.tool().name();
        String conchTitle = blank(conch.title()) ? conch.conch() : conch.title();
        String group = action.group();
        String groupTitle = group == null ? null : CapabilityGroups.displayTitle(conch, group);
        String parentGroup = null;
        String parentGroupTitle = null;
        if (group != null) {
            int slash = group.indexOf('/');
            parentGroup = slash < 0 ? group : group.substring(0, slash);
            parentGroupTitle = CapabilityGroups.displayTitle(conch, parentGroup);
        }

        EnumMap<Field, String> fields = new EnumMap<>(Field.class);
        // NAME：只放能力名和上游工具名，不放 conch__ 前缀，避免规则包名按能力名加权。
        StringBuilder nameText = new StringBuilder();
        append(nameText, action.name());
        append(nameText, upstreamName);
        fields.put(Field.NAME, nameText.toString());

        fields.put(Field.TITLE, nullToEmpty(action.title()));

        StringBuilder groupText = new StringBuilder();
        if (group != null) {
            append(groupText, group);
            append(groupText, groupTitle);
            GroupDef def = CapabilityGroups.find(conch, group);
            if (def != null) {
                append(groupText, def.description());
            }
            if (parentGroup != null && !parentGroup.equals(group)) {
                GroupDef parentDef = CapabilityGroups.find(conch, parentGroup);
                if (parentDef != null) {
                    append(groupText, parentDef.description());
                }
            }
        }
        fields.put(Field.GROUP, groupText.toString());

        fields.put(Field.DESCRIPTION, nullToEmpty(action.description()));

        StringBuilder paramsNotes = new StringBuilder();
        for (Map.Entry<String, ParamSpec> entry : action.input().entrySet()) {
            append(paramsNotes, entry.getKey());
            if (entry.getValue() != null) {
                append(paramsNotes, entry.getValue().description());
            }
        }
        if (action.tool() != null && action.tool().inputSchema() != null) {
            int[] budget = {SCHEMA_MAX_FIELDS};
            extractSchemaText(action.tool().inputSchema(), paramsNotes, 0, budget);
        }
        append(paramsNotes, action.notes());
        fields.put(Field.PARAMS_NOTES, paramsNotes.toString());

        StringBuilder conchText = new StringBuilder();
        append(conchText, conch.conch());
        append(conchText, conch.title());
        append(conchText, conch.description());
        fields.put(Field.CONCH, conchText.toString());

        return new SearchDocument(
                toolName,
                action.name(),
                upstreamName,
                conch.conch(),
                conchTitle,
                action.title(),
                summarize(action.title(), action.description()),
                CapabilityHttp.readOnly(action),
                action.kind(),
                action.mcp().consoleConfirm(),
                group,
                groupTitle,
                parentGroup,
                parentGroupTitle,
                action.inputJsonSchema().get("properties"),
                action.inputJsonSchema().get("required"),
                fields);
    }

    static SearchDocument ofDevTool(
            McpSchema.Tool tool,
            String shortTitle,
            boolean readOnly,
            CapabilityKind kind
    ) {
        String toolName = tool.name();
        String actionName = toolName.startsWith(McpCatalog.DEV_PREFIX)
                ? toolName.substring(McpCatalog.DEV_PREFIX.length())
                : toolName;

        EnumMap<Field, String> fields = new EnumMap<>(Field.class);
        fields.put(Field.NAME, actionName);
        fields.put(Field.TITLE, nullToEmpty(shortTitle));
        fields.put(Field.GROUP, "");
        fields.put(Field.DESCRIPTION, nullToEmpty(tool.description()));
        fields.put(Field.PARAMS_NOTES, "");
        fields.put(Field.CONCH, McpCatalog.DEV_CONCH + " " + McpCatalog.DEV_TITLE);

        return new SearchDocument(
                toolName,
                actionName,
                null,
                McpCatalog.DEV_CONCH,
                McpCatalog.DEV_TITLE,
                shortTitle,
                summarize(shortTitle, tool.description()),
                readOnly,
                kind,
                false,
                null,
                null,
                null,
                null,
                tool.inputSchema() == null ? null : tool.inputSchema().get("properties"),
                tool.inputSchema() == null ? null : tool.inputSchema().get("required"),
                fields);
    }

    String toolName() {
        return toolName;
    }

    String conch() {
        return conch;
    }

    String conchTitle() {
        return conchTitle;
    }

    String title() {
        return title;
    }

    String summary() {
        return summary;
    }

    CapabilityKind kind() {
        return kind;
    }

    String group() {
        return group;
    }

    String groupTitle() {
        return groupTitle;
    }

    String parentGroup() {
        return parentGroup;
    }

    String parentGroupTitle() {
        return parentGroupTitle;
    }

    boolean matchesExactIdentifier(String normalizedQuery) {
        if (normalizedQuery == null || normalizedQuery.isEmpty()) {
            return false;
        }
        return normalizedQuery.equals(normalizedToolName)
                || normalizedQuery.equals(normalizedActionName)
                || (normalizedUpstreamName != null && normalizedQuery.equals(normalizedUpstreamName));
    }

    int fieldLength(Field field) {
        return fieldLengths.getOrDefault(field, 0);
    }

    int tf(Field field, String token) {
        int exact = termFreqs.getOrDefault(field, Map.of()).getOrDefault(token, 0);
        if (exact > 0) {
            return exact;
        }
        // 单字中文查询（如「查」「删」）兜底按归一化文本计数，避免文档索引膨胀单字噪音。
        if (SearchTokenizer.isSingleHanToken(token)) {
            return countOccurrences(normalizedFields.getOrDefault(field, ""), token);
        }
        return 0;
    }

    boolean hasTokenAnywhere(String token) {
        for (Field field : Field.values()) {
            if (tf(field, token) > 0) {
                return true;
            }
        }
        return false;
    }

    boolean containsLiteralIn(Field field, String normalizedPhrase) {
        if (normalizedPhrase == null || normalizedPhrase.isEmpty()) {
            return false;
        }
        return normalizedFields.getOrDefault(field, "").contains(normalizedPhrase);
    }

    boolean containsLiteralInPrimary(String normalizedPhrase) {
        return containsLiteralIn(Field.NAME, normalizedPhrase)
                || containsLiteralIn(Field.TITLE, normalizedPhrase)
                || containsLiteralIn(Field.GROUP, normalizedPhrase);
    }

    boolean containsLiteralInCapability(String normalizedPhrase) {
        return containsLiteralInPrimary(normalizedPhrase)
                || containsLiteralIn(Field.DESCRIPTION, normalizedPhrase)
                || containsLiteralIn(Field.PARAMS_NOTES, normalizedPhrase);
    }

    boolean containsLiteralInConch(String normalizedPhrase) {
        return containsLiteralIn(Field.CONCH, normalizedPhrase);
    }

    Map<String, Object> toMatchRow() {
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("name", toolName);
        row.put("title", title);
        if (summary != null) {
            row.put("summary", summary);
        }
        row.put("readOnly", readOnly);
        row.put("kind", kind.wire());
        row.put("callWith", McpCatalog.callWith(kind));
        if (consoleConfirm) {
            row.put("consoleConfirm", true);
        }
        row.put("params", params);
        if (!requiredParams.isEmpty()) {
            row.put("required", requiredParams);
        }
        if (paramsTruncated) {
            row.put("paramsTruncated", true);
        }
        if (group != null) {
            row.put("group", group);
            row.put("groupTitle", groupTitle);
        }
        return row;
    }

    static String summarize(String title, String description) {
        if (description == null || description.isBlank()) {
            return null;
        }
        String collapsed = description.replaceAll("[\\s\\p{Z}]+", " ").strip();
        if (collapsed.isEmpty()) {
            return null;
        }
        if (title != null && !title.isBlank()) {
            String normTitle = stripTrailingPunct(title.replaceAll("[\\s\\p{Z}]+", " ").strip());
            String normDesc = stripTrailingPunct(collapsed);
            if (normTitle.equalsIgnoreCase(normDesc)) {
                return null;
            }
        }
        int cpCount = collapsed.codePointCount(0, collapsed.length());
        if (cpCount <= SUMMARY_MAX_CODE_POINTS) {
            return collapsed;
        }
        int cut = collapsed.offsetByCodePoints(0, SUMMARY_MAX_CODE_POINTS - 1);
        return collapsed.substring(0, cut).stripTrailing() + "…";
    }

    private static String stripTrailingPunct(String s) {
        int end = s.length();
        while (end > 0) {
            char c = s.charAt(end - 1);
            if (c == '。' || c == '.' || c == '！' || c == '!' || c == '；' || c == ';') {
                end--;
            } else {
                break;
            }
        }
        return s.substring(0, end);
    }

    private static void extractSchemaText(Map<?, ?> schema, StringBuilder out, int depth, int[] budget) {
        if (schema == null || depth >= SCHEMA_MAX_DEPTH || budget[0] <= 0) {
            return;
        }
        Object props = schema.get("properties");
        if (props instanceof Map<?, ?> propMap) {
            for (Map.Entry<?, ?> entry : propMap.entrySet()) {
                if (budget[0] <= 0) {
                    return;
                }
                budget[0]--;
                if (entry.getKey() != null) {
                    append(out, String.valueOf(entry.getKey()));
                }
                if (entry.getValue() instanceof Map<?, ?> propSchema) {
                    if (propSchema.get("title") instanceof String t) {
                        append(out, t);
                    }
                    if (propSchema.get("description") instanceof String d) {
                        append(out, d);
                    }
                    extractSchemaText(propSchema, out, depth + 1, budget);
                }
            }
        }
        Object items = schema.get("items");
        if (items instanceof Map<?, ?> itemSchema) {
            extractSchemaText(itemSchema, out, depth + 1, budget);
        }
    }

    private static int countOccurrences(String haystack, String needle) {
        if (haystack.isEmpty() || needle.isEmpty()) {
            return 0;
        }
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static void append(StringBuilder out, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        if (!out.isEmpty()) {
            out.append(' ');
        }
        out.append(text.strip());
    }

    private static String nullToEmpty(String text) {
        return text == null ? "" : text;
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }
}
