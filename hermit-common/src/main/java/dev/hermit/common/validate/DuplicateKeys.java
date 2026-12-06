package dev.hermit.common.validate;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

import dev.hermit.common.model.ConchDoc;

/**
 * 全树扫描 YAML 映射中的重复键（带行号）。
 * {@code actions}、{@code scripts}、{@code groups}（含 {@code children}）和 {@code auth.exports}
 * 已有各自专门的重复检查，这里跳过这四处直接子键，避免重复报错；其余所有层级的重复键均报
 * {@link ValidationCodes#DUPLICATE_KEY}。
 */
public final class DuplicateKeys {

    private DuplicateKeys() {
    }

    /** 1.18.0 及以上规则包将全树重复键视为错误，更低版本降为警告以兼容存量包。 */
    public static boolean strict(ConchDoc doc) {
        return doc != null && doc.minCrabVersion().compareTo(V118Checks.MIN_CRAB_VERSION) >= 0;
    }

    public static List<ValidationIssue> find(String yaml) {
        Node root = compose(yaml);
        if (root == null) {
            return List.of();
        }
        IdentityHashMap<Node, Boolean> visited = new IdentityHashMap<>();
        ArrayList<ValidationIssue> issues = new ArrayList<>();
        walk(root, "", visited, issues);
        return List.copyOf(issues);
    }

    private static void walk(
            Node node,
            String path,
            IdentityHashMap<Node, Boolean> visited,
            List<ValidationIssue> issues
    ) {
        if (node == null || visited.put(node, Boolean.TRUE) != null) {
            return;
        }
        if (node instanceof MappingNode mapping) {
            boolean delegated = isDelegatedMapping(path);
            LinkedHashMap<String, Integer> seen = new LinkedHashMap<>();
            for (NodeTuple tuple : mapping.getValue()) {
                String keyName = tuple.getKeyNode() instanceof ScalarNode scalar ? scalar.getValue() : null;
                String childPath = childPath(path, keyName);
                if (keyName != null && !delegated) {
                    int line = lineOf(tuple.getKeyNode());
                    Integer previous = seen.putIfAbsent(keyName, line);
                    if (previous != null) {
                        issues.add(new ValidationIssue(
                                ValidationCodes.DUPLICATE_KEY,
                                childPath,
                                message(keyName),
                                positive(line)));
                    }
                }
                walk(tuple.getValueNode(), childPath, visited, issues);
            }
            return;
        }
        if (node instanceof SequenceNode sequence) {
            List<Node> items = sequence.getValue();
            for (int i = 0; i < items.size(); i++) {
                walk(items.get(i), path + "[" + i + "]", visited, issues);
            }
        }
    }

    private static boolean isDelegatedMapping(String path) {
        if ("actions".equals(path)
                || "scripts".equals(path)
                || "groups".equals(path)
                || "auth.exports".equals(path)) {
            return true;
        }
        if (path.startsWith("groups.") && path.endsWith(".children")) {
            int middleDot = path.indexOf('.', "groups.".length());
            return middleDot == path.length() - ".children".length();
        }
        return false;
    }

    private static Node compose(String yaml) {
        if (yaml == null || yaml.isEmpty()) {
            return null;
        }
        try {
            LoaderOptions options = new LoaderOptions();
            options.setCodePointLimit(4 * 1024 * 1024);
            options.setAllowDuplicateKeys(true);
            // Jackson 解析不受 SnakeYAML 默认 50 层的限制；这里放宽，免得深层入参 schema 让重复键检查整体失效。
            options.setNestingDepthLimit(1000);
            return new Yaml(options).compose(new StringReader(yaml));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static int lineOf(Node key) {
        Mark mark = key.getStartMark();
        if (mark == null || mark.getLine() < 0) {
            return 0;
        }
        return mark.getLine() + 1;
    }

    private static Integer positive(int line) {
        return line > 0 ? line : null;
    }

    private static String childPath(String parent, String key) {
        if (key == null || key.isEmpty() || key.length() > 64 || !simple(key)) {
            return parent;
        }
        return parent.isEmpty() ? key : parent + "." + key;
    }

    private static boolean simple(String name) {
        for (int i = 0; i < name.length(); i++) {
            char current = name.charAt(i);
            if (current != '_' && current != '-' && !Character.isLetterOrDigit(current)) {
                return false;
            }
        }
        return true;
    }

    private static String message(String name) {
        if (name.isEmpty() || name.length() > 64) {
            return "存在重复的键";
        }
        return "重复的键 " + name;
    }
}
