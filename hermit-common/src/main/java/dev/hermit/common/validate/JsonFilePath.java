package dev.hermit.common.validate;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * {@code request.download.from_json}、{@code filename_json}、{@code content_type_json} 使用的确定性 JSON 路径。
 * 仅支持单遍流式求值的路径子集：以 {@code $} 开头，由若干字段段（{@code .field}、{@code ['field']}、{@code ["field"]}）
 * 和非负整数数组下标段（{@code [0]}）组成；不支持通配符 {@code *}、递归下降 {@code ..} 或过滤表达式。
 */
public final class JsonFilePath {

    public sealed interface Segment permits Field, Index {
    }

    public record Field(String name) implements Segment {
        public Field {
            Objects.requireNonNull(name, "name");
        }
    }

    public record Index(int index) implements Segment {
        public Index {
            if (index < 0) {
                throw new IllegalArgumentException("index must be >= 0");
            }
        }
    }

    private final String raw;
    private final List<Segment> segments;

    private JsonFilePath(String raw, List<Segment> segments) {
        this.raw = raw;
        this.segments = List.copyOf(segments);
    }

    public String raw() {
        return raw;
    }

    public List<Segment> segments() {
        return segments;
    }

    /** 解析合法路径；不合法返回 {@code null}。 */
    public static JsonFilePath parse(String expr) {
        if (expr == null) {
            return null;
        }
        String trimmed = expr.trim();
        if (trimmed.length() < 2 || trimmed.charAt(0) != '$') {
            return null;
        }
        ArrayList<Segment> out = new ArrayList<>();
        int i = 1;
        int len = trimmed.length();
        while (i < len) {
            char c = trimmed.charAt(i);
            if (c == '.') {
                i++;
                if (i >= len || trimmed.charAt(i) == '.') {
                    // 拒绝尾随点号与递归下降 ..
                    return null;
                }
                int start = i;
                while (i < len) {
                    char ch = trimmed.charAt(i);
                    if (ch == '.' || ch == '[') {
                        break;
                    }
                    if (!validBareChar(ch)) {
                        return null;
                    }
                    i++;
                }
                if (i == start) {
                    return null;
                }
                out.add(new Field(trimmed.substring(start, i)));
            } else if (c == '[') {
                i++;
                if (i >= len) {
                    return null;
                }
                char next = trimmed.charAt(i);
                if (next == '\'' || next == '"') {
                    char quote = next;
                    i++;
                    StringBuilder key = new StringBuilder();
                    boolean closed = false;
                    while (i < len) {
                        char ch = trimmed.charAt(i++);
                        if (ch == '\\') {
                            if (i >= len) {
                                return null;
                            }
                            char esc = trimmed.charAt(i++);
                            switch (esc) {
                                case '\\', '\'', '"' -> key.append(esc);
                                case 'n' -> key.append('\n');
                                case 'r' -> key.append('\r');
                                case 't' -> key.append('\t');
                                default -> {
                                    return null;
                                }
                            }
                        } else if (ch == quote) {
                            closed = true;
                            break;
                        } else {
                            key.append(ch);
                        }
                    }
                    if (!closed || i >= len || trimmed.charAt(i) != ']') {
                        return null;
                    }
                    i++;
                    out.add(new Field(key.toString()));
                } else if (next >= '0' && next <= '9') {
                    int start = i;
                    while (i < len && trimmed.charAt(i) >= '0' && trimmed.charAt(i) <= '9') {
                        i++;
                    }
                    if (i >= len || trimmed.charAt(i) != ']') {
                        return null;
                    }
                    if (i - start > 1 && trimmed.charAt(start) == '0') {
                        return null;
                    }
                    int index;
                    try {
                        index = Integer.parseInt(trimmed.substring(start, i));
                    } catch (NumberFormatException ex) {
                        return null;
                    }
                    i++;
                    out.add(new Index(index));
                } else {
                    return null;
                }
            } else {
                return null;
            }
        }
        return out.isEmpty() ? null : new JsonFilePath(trimmed, out);
    }

    private static boolean validBareChar(char ch) {
        if (ch <= 0x20 || ch == 0x7f) {
            return false;
        }
        return switch (ch) {
            case '.', '[', ']', '\'', '"', '$', '*', '?', '(', ')', '{', '}', ',', ':', '`' -> false;
            default -> true;
        };
    }

    @Override
    public String toString() {
        return raw;
    }
}
