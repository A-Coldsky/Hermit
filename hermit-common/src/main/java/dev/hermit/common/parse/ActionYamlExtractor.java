package dev.hermit.common.parse;

import java.io.StringReader;
import java.util.Optional;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;

/**
 * 从原始 Conch YAML 文本中按原文件行号精确截取单个 {@code actions.<name>} 片段。
 * 完整保留原文件的注释、缩进与 1-based 起止行号，仅用于只读查看，不改写原包内容。
 */
public final class ActionYamlExtractor {
    private static final int MAX_CODE_POINTS = 4 * 1024 * 1024;

    private ActionYamlExtractor() {
    }

    public record Slice(String action, int startLine, int endLine, String yaml) {
    }

    public static Optional<Slice> extract(String rawYaml, String actionName) {
        if (rawYaml == null || rawYaml.isBlank() || actionName == null || actionName.isBlank()) {
            return Optional.empty();
        }
        String normalized = rawYaml.replace("\r\n", "\n").replace('\r', '\n');
        Node root;
        try {
            LoaderOptions options = new LoaderOptions();
            options.setCodePointLimit(MAX_CODE_POINTS);
            options.setMaxAliasesForCollections(0);
            options.setAllowDuplicateKeys(true);
            root = new Yaml(options).compose(new StringReader(normalized));
        } catch (YAMLException ex) {
            return Optional.empty();
        }
        if (!(root instanceof MappingNode rootMap)) {
            return Optional.empty();
        }
        Node actionsNode = findLastValue(rootMap, "actions");
        if (!(actionsNode instanceof MappingNode actionsMap)) {
            return Optional.empty();
        }
        NodeTuple actionTuple = findLastTuple(actionsMap, actionName);
        if (actionTuple == null) {
            return Optional.empty();
        }
        Mark keyStart = actionTuple.getKeyNode().getStartMark();
        Mark valueEnd = actionTuple.getValueNode().getEndMark();
        if (keyStart == null || valueEnd == null) {
            return Optional.empty();
        }
        if (actionsMap.getFlowStyle() == DumperOptions.FlowStyle.FLOW) {
            int startIdx = Math.max(0, Math.min(keyStart.getIndex(), normalized.length()));
            int endIdx = Math.max(startIdx, Math.min(valueEnd.getIndex(), normalized.length()));
            int startLine = keyStart.getLine() + 1;
            int endLine = valueEnd.getLine() + 1;
            if (valueEnd.getColumn() == 0 && endLine > startLine) {
                endLine--;
            }
            return Optional.of(new Slice(actionName, startLine, Math.max(startLine, endLine), normalized.substring(startIdx, endIdx)));
        }

        String[] lines = normalized.split("\n", -1);
        if (lines.length == 0) {
            return Optional.empty();
        }
        int startLine0 = Math.max(0, Math.min(keyStart.getLine(), lines.length - 1));
        int endLine0 = Math.max(startLine0, Math.min(valueEnd.getLine(), lines.length - 1));
        if (endLine0 > startLine0) {
            int endCol = Math.max(0, Math.min(valueEnd.getColumn(), lines[endLine0].length()));
            if (lines[endLine0].substring(0, endCol).trim().isEmpty()) {
                endLine0--;
            }
        }
        int keyIndent = keyStart.getColumn();
        while (endLine0 > startLine0 && isTrailingNonMemberLine(lines[endLine0], keyIndent)) {
            endLine0--;
        }

        StringBuilder out = new StringBuilder();
        for (int i = startLine0; i <= endLine0; i++) {
            if (i > startLine0) {
                out.append('\n');
            }
            out.append(lines[i]);
        }
        return Optional.of(new Slice(actionName, startLine0 + 1, endLine0 + 1, out.toString()));
    }

    private static Node findLastValue(MappingNode map, String key) {
        NodeTuple tuple = findLastTuple(map, key);
        return tuple == null ? null : tuple.getValueNode();
    }

    private static NodeTuple findLastTuple(MappingNode map, String key) {
        NodeTuple found = null;
        for (NodeTuple tuple : map.getValue()) {
            if (tuple.getKeyNode() instanceof ScalarNode scalar && key.equals(scalar.getValue())) {
                found = tuple;
            }
        }
        return found;
    }

    private static boolean isTrailingNonMemberLine(String line, int keyIndent) {
        int spaces = leadingSpaces(line);
        String trimmed = line.trim();
        if (trimmed.isEmpty()) {
            return true;
        }
        return trimmed.startsWith("#") && spaces <= keyIndent;
    }

    private static int leadingSpaces(String line) {
        int count = 0;
        while (count < line.length() && line.charAt(count) == ' ') {
            count++;
        }
        return count;
    }
}
