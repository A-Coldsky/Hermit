package dev.hermit.common.validate;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.events.AliasEvent;
import org.yaml.snakeyaml.events.DocumentEndEvent;
import org.yaml.snakeyaml.events.DocumentStartEvent;
import org.yaml.snakeyaml.events.Event;
import org.yaml.snakeyaml.events.MappingEndEvent;
import org.yaml.snakeyaml.events.MappingStartEvent;
import org.yaml.snakeyaml.events.ScalarEvent;
import org.yaml.snakeyaml.events.SequenceEndEvent;
import org.yaml.snakeyaml.events.SequenceStartEvent;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import dev.hermit.common.model.ConchDoc;

/**
 * 全树扫描 YAML 映射中的重复键（带行号）。
 * {@code actions}、{@code scripts}、{@code groups}（含 {@code children}）和 {@code auth.exports}
 * 已有各自专门的重复检查，这里跳过这四处直接子键，避免重复报错；其余所有层级的重复键均报
 * {@link ValidationCodes#DUPLICATE_KEY}。
 */
public final class DuplicateKeys {

    private static final int MAX_DEPTH = 1000;

    private DuplicateKeys() {
    }

    /** 1.18.0 及以上规则包将全树重复键视为错误，更低版本降为警告以兼容存量包。 */
    public static boolean strict(ConchDoc doc) {
        return doc != null && doc.minCrabVersion().compareTo(V118Checks.MIN_CRAB_VERSION) >= 0;
    }

    public static List<ValidationIssue> find(String yaml) {
        Node root = composeFirst(yaml);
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

    /**
     * 直接从 SnakeYAML 事件流组装第一篇文档（保留行号），到首个 {@link DocumentEndEvent} 即停：
     * 避免多文档（{@code ---}）、旧包未定义别名或 50 层以上嵌套让重复键检查和行号定位静默失效。
     */
    static Node composeFirst(String yaml) {
        if (yaml == null || yaml.isEmpty()) {
            return null;
        }
        try {
            LoaderOptions options = new LoaderOptions();
            options.setCodePointLimit(4 * 1024 * 1024);
            Iterator<Event> events = new Yaml(options).parse(new StringReader(yaml)).iterator();
            while (events.hasNext()) {
                Event event = events.next();
                if (event instanceof DocumentStartEvent) {
                    if (!events.hasNext()) {
                        return null;
                    }
                    Event first = events.next();
                    if (first instanceof DocumentEndEvent) {
                        return null;
                    }
                    return readNode(first, events, 0);
                }
            }
            return null;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static Node readNode(Event current, Iterator<Event> events, int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalStateException("yaml nesting depth exceeded");
        }
        if (current instanceof ScalarEvent scalar) {
            String value = scalar.getValue() == null ? "" : scalar.getValue();
            return new ScalarNode(
                    Tag.STR,
                    value,
                    scalar.getStartMark(),
                    scalar.getEndMark(),
                    scalar.getScalarStyle());
        }
        if (current instanceof AliasEvent alias) {
            // Jackson YAMLParser 把未展开的别名当普通字符串；这里按叶子标量保留，不因未定义别名中断扫描。
            String value = alias.getAnchor() == null ? "" : alias.getAnchor();
            return new ScalarNode(
                    Tag.STR,
                    value,
                    alias.getStartMark(),
                    alias.getEndMark(),
                    DumperOptions.ScalarStyle.PLAIN);
        }
        if (current instanceof SequenceStartEvent seq) {
            ArrayList<Node> items = new ArrayList<>();
            Mark endMark = seq.getEndMark();
            while (events.hasNext()) {
                Event next = events.next();
                if (next instanceof SequenceEndEvent) {
                    endMark = next.getEndMark();
                    break;
                }
                items.add(readNode(next, events, depth + 1));
            }
            return new SequenceNode(Tag.SEQ, true, items, seq.getStartMark(), endMark, seq.getFlowStyle());
        }
        if (current instanceof MappingStartEvent map) {
            ArrayList<NodeTuple> tuples = new ArrayList<>();
            Mark endMark = map.getEndMark();
            while (events.hasNext()) {
                Event keyEvent = events.next();
                if (keyEvent instanceof MappingEndEvent) {
                    endMark = keyEvent.getEndMark();
                    break;
                }
                Node key = readNode(keyEvent, events, depth + 1);
                if (!events.hasNext()) {
                    break;
                }
                Node value = readNode(events.next(), events, depth + 1);
                tuples.add(new NodeTuple(key, value));
            }
            return new MappingNode(Tag.MAP, true, tuples, map.getStartMark(), endMark, map.getFlowStyle());
        }
        return new ScalarNode(Tag.STR, "", current.getStartMark(), current.getEndMark(), DumperOptions.ScalarStyle.PLAIN);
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
