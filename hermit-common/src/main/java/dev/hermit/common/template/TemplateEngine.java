package dev.hermit.common.template;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

public final class TemplateEngine {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final FilterRegistry registry;

    public TemplateEngine() {
        this(FilterRegistry.defaults());
    }

    public TemplateEngine(FilterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "registry");
    }

    public Object render(Object tree, Map<String, Object> vars) {
        Objects.requireNonNull(vars, "vars");
        return renderValue(tree, vars);
    }

    public Set<String> referencedPaths(Object tree) {
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        collect(tree, paths);
        return Collections.unmodifiableSet(paths);
    }

    private Object renderValue(Object tree, Map<String, Object> vars) {
        if (tree instanceof Map<?, ?> map) {
            LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), renderValue(entry.getValue(), vars));
            }
            return Collections.unmodifiableMap(copy);
        }
        if (tree instanceof List<?> list) {
            ArrayList<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(renderValue(item, vars));
            }
            return Collections.unmodifiableList(copy);
        }
        if (tree instanceof String text) {
            return renderString(text, vars);
        }
        return tree;
    }

    private Object renderString(String text, Map<String, Object> vars) {
        Expressions.Parsed parsed = Expressions.parse(text);
        if (parsed.exact()) {
            return eval((Expressions.Expr) parsed.segments().get(0), vars);
        }
        StringBuilder rendered = new StringBuilder();
        for (Expressions.Segment segment : parsed.segments()) {
            if (segment instanceof Expressions.Text literal) {
                rendered.append(literal.text());
            } else if (segment instanceof Expressions.Expr expr) {
                Object value = eval(expr, vars);
                if (value != null) {
                    rendered.append(stringify(value, expr.path()));
                }
            }
        }
        return rendered.toString();
    }

    private static String stringify(Object value, String path) {
        if (value instanceof Map<?, ?> || value instanceof List<?>) {
            try {
                return JSON.writeValueAsString(value);
            } catch (JsonProcessingException ex) {
                throw new TemplateException(path, "值无法序列化为 JSON");
            }
        }
        return String.valueOf(value);
    }

    private Object eval(Expressions.Expr expr, Map<String, Object> vars) {
        boolean hasDefault = false;
        boolean hasDate = false;
        for (Expressions.FilterCall call : expr.filters()) {
            if ("default".equals(call.name())) {
                hasDefault = true;
            }
            if ("date".equals(call.name())) {
                hasDate = true;
            }
        }
        Resolved resolved = resolve(expr.path(), vars, hasDate);
        if (resolved.missing && !hasDefault) {
            throw new TemplateException(expr.path(), "路径不存在: " + expr.path());
        }
        Object value = resolved.missing ? null : resolved.value;
        return applyFilters(expr.path(), value, expr.filters(), vars);
    }

    /** 对已有值应用 {@code extract.filter} 链式过滤器，与模板共用同一套语法和惰性 {@code default} 语义。 */
    public Object applyFilterChain(Object value, String chain, Map<String, Object> vars) {
        Objects.requireNonNull(vars, "vars");
        if (chain == null || chain.isBlank()) {
            return value;
        }
        List<Expressions.FilterCall> calls = Expressions.parseFilterChain(chain);
        return applyFilters(null, value, calls, vars);
    }

    private Object applyFilters(
            String path,
            Object initial,
            List<Expressions.FilterCall> calls,
            Map<String, Object> vars
    ) {
        Object value = initial;
        for (int i = 0; i < calls.size(); i++) {
            Expressions.FilterCall call = calls.get(i);
            Filter filter = registry.get(call.name());
            if (filter == null) {
                throw new TemplateException(path, "未知过滤器: " + call.name());
            }
            if ("default".equals(call.name()) && call.args().size() == 1) {
                boolean empty = value == null || (value instanceof String text && text.isEmpty());
                if (!empty) {
                    continue;
                }
                boolean allowMissing = hasLaterDefault(calls, i);
                boolean allowNow = hasLaterDate(calls, i);
                Object fallback = evalArg(call.args().get(0), vars, allowMissing, allowNow);
                value = fallback;
                continue;
            }
            ArrayList<Object> args = new ArrayList<>(call.args().size());
            for (Expressions.Arg arg : call.args()) {
                args.add(evalArg(arg, vars, false, false));
            }
            try {
                value = filter.apply(value, args);
            } catch (TemplateException ex) {
                if (path != null && (ex.path() == null || ex.path().isEmpty())) {
                    throw new TemplateException(path, ex.getMessage(), ex);
                }
                throw ex;
            }
        }
        return value;
    }

    private static boolean hasLaterDefault(List<Expressions.FilterCall> calls, int afterIndex) {
        for (int i = afterIndex + 1; i < calls.size(); i++) {
            if ("default".equals(calls.get(i).name())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasLaterDate(List<Expressions.FilterCall> calls, int afterIndex) {
        for (int i = afterIndex + 1; i < calls.size(); i++) {
            if ("date".equals(calls.get(i).name())) {
                return true;
            }
        }
        return false;
    }

    private Object evalArg(Expressions.Arg arg, Map<String, Object> vars, boolean allowMissing, boolean allowNow) {
        if (arg instanceof Expressions.Literal literal) {
            return literal.value();
        }
        Expressions.PathArg path = (Expressions.PathArg) arg;
        Resolved resolved = resolve(path.path(), vars, allowNow);
        if (resolved.missing) {
            if (allowMissing) {
                return null;
            }
            throw new TemplateException(path.path(), "路径不存在: " + path.path());
        }
        return resolved.value;
    }

    /**
     * Paths referenced by a template. A {@code default} filter marks that path handled.
     * Arguments of a filter stay unhandled unless a later {@code default} in the same chain catches them.
     */
    public List<TemplateRef> templateRefs(String template) {
        if (template == null) {
            return List.of();
        }
        ArrayList<TemplateRef> refs = new ArrayList<>();
        Expressions.Parsed parsed = Expressions.parse(template);
        for (Expressions.Segment segment : parsed.segments()) {
            if (!(segment instanceof Expressions.Expr expr)) {
                continue;
            }
            boolean handled = false;
            List<Expressions.FilterCall> calls = expr.filters();
            for (int i = 0; i < calls.size(); i++) {
                Expressions.FilterCall call = calls.get(i);
                boolean isDefault = "default".equals(call.name());
                if (isDefault) {
                    handled = true;
                }
                boolean argHandled = isDefault && hasLaterDefault(calls, i);
                for (Expressions.Arg arg : call.args()) {
                    if (arg instanceof Expressions.PathArg path) {
                        refs.add(new TemplateRef(path.path(), argHandled));
                    }
                }
            }
            refs.add(new TemplateRef(expr.path(), handled));
        }
        return List.copyOf(refs);
    }

    /** {@code extract.filter} 链式写法中引用的变量路径。 */
    public List<TemplateRef> filterChainRefs(String chain) {
        if (chain == null || chain.isBlank()) {
            return List.of();
        }
        ArrayList<TemplateRef> refs = new ArrayList<>();
        List<Expressions.FilterCall> calls = Expressions.parseFilterChain(chain);
        for (int i = 0; i < calls.size(); i++) {
            Expressions.FilterCall call = calls.get(i);
            boolean argHandled = "default".equals(call.name()) && hasLaterDefault(calls, i);
            for (Expressions.Arg arg : call.args()) {
                if (arg instanceof Expressions.PathArg path) {
                    refs.add(new TemplateRef(path.path(), argHandled));
                }
            }
        }
        return List.copyOf(refs);
    }

    /** 模板中出现的所有过滤器调用（含名称、实参个数以及是否使用了布尔字面量参数）。 */
    public List<FilterUse> templateFilters(String template) {
        if (template == null) {
            return List.of();
        }
        ArrayList<FilterUse> uses = new ArrayList<>();
        Expressions.Parsed parsed = Expressions.parse(template);
        for (Expressions.Segment segment : parsed.segments()) {
            if (segment instanceof Expressions.Expr expr) {
                collectFilterUses(expr.filters(), uses);
            }
        }
        return List.copyOf(uses);
    }

    /** {@code extract.filter} 链式写法中出现的所有过滤器调用。 */
    public List<FilterUse> filterChainFilters(String chain) {
        if (chain == null || chain.isBlank()) {
            return List.of();
        }
        ArrayList<FilterUse> uses = new ArrayList<>();
        collectFilterUses(Expressions.parseFilterChain(chain), uses);
        return List.copyOf(uses);
    }

    /** 一次解析 {@code extract.filter} 链，返回过滤器调用、引用变量路径及末尾多余管道符标记。 */
    public FilterChainInfo inspectFilterChain(String chain) {
        if (chain == null || chain.isBlank()) {
            return new FilterChainInfo(List.of(), List.of(), false);
        }
        Expressions.ParsedFilterChain parsed = Expressions.parseFilterChainDetail(chain);
        List<Expressions.FilterCall> calls = parsed.calls();
        ArrayList<FilterUse> uses = new ArrayList<>(calls.size());
        collectFilterUses(calls, uses);
        ArrayList<TemplateRef> refs = new ArrayList<>();
        for (int i = 0; i < calls.size(); i++) {
            Expressions.FilterCall call = calls.get(i);
            boolean argHandled = "default".equals(call.name()) && hasLaterDefault(calls, i);
            for (Expressions.Arg arg : call.args()) {
                if (arg instanceof Expressions.PathArg path) {
                    refs.add(new TemplateRef(path.path(), argHandled));
                }
            }
        }
        return new FilterChainInfo(List.copyOf(uses), List.copyOf(refs), parsed.trailingPipe());
    }

    private static void collectFilterUses(List<Expressions.FilterCall> calls, List<FilterUse> out) {
        for (Expressions.FilterCall call : calls) {
            boolean hasBool = false;
            for (Expressions.Arg arg : call.args()) {
                if (arg instanceof Expressions.Literal lit && lit.value() instanceof Boolean) {
                    hasBool = true;
                    break;
                }
            }
            out.add(new FilterUse(call.name(), call.args().size(), hasBool));
        }
    }

    /** 校验独立变量路径（不含 {@code {{ }}} 与管道）的语法并返回规范化路径。 */
    public static String validatePath(String rawPath) {
        return Expressions.parsePathOnly(rawPath);
    }

    /** 按模板路径语义读取变量（支持点路径、数字下标、引号下标及 {@code response.headers} 忽略大小写）。 */
    public Lookup lookupPath(String rawPath, Map<String, Object> vars) {
        Objects.requireNonNull(vars, "vars");
        if (rawPath == null || rawPath.isBlank()) {
            return Lookup.MISSING;
        }
        String canonical;
        try {
            canonical = Expressions.parsePathOnly(rawPath);
        } catch (TemplateException ex) {
            return Lookup.MISSING;
        }
        Resolved resolved = resolve(canonical, vars, false);
        return resolved.missing ? Lookup.MISSING : new Lookup(true, resolved.value);
    }

    public record FilterUse(String name, int argCount, boolean booleanLiteral) {
    }

    public record FilterChainInfo(List<FilterUse> filters, List<TemplateRef> refs, boolean trailingPipe) {
    }

    public record Lookup(boolean found, Object value) {
        public static final Lookup MISSING = new Lookup(false, null);
    }

    /** True when any template under {@code node} applies a filter with this name. Invalid templates are false. */
    public boolean usesFilter(Object node, String filter) {
        if (filter == null || filter.isEmpty()) {
            return false;
        }
        try {
            return containsFilter(node, filter);
        } catch (TemplateException ex) {
            return false;
        }
    }

    /** True when any template under {@code node} reads {@code credential} or {@code credential.*}. */
    public boolean referencesCredential(Object node) {
        try {
            LinkedHashSet<String> paths = new LinkedHashSet<>();
            collect(node, paths);
            for (String path : paths) {
                if ("credential".equals(path) || path.startsWith("credential.") || path.startsWith("credential[")) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private boolean containsFilter(Object node, String filter) {
        if (node instanceof String text) {
            Expressions.Parsed parsed = Expressions.parse(text);
            for (Expressions.Segment segment : parsed.segments()) {
                if (segment instanceof Expressions.Expr expr) {
                    for (Expressions.FilterCall call : expr.filters()) {
                        if (filter.equals(call.name())) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
        if (node instanceof Map<?, ?> map) {
            for (Object value : map.values()) {
                if (containsFilter(value, filter)) {
                    return true;
                }
            }
            return false;
        }
        if (node instanceof List<?> list) {
            for (Object item : list) {
                if (containsFilter(item, filter)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void collect(Object node, Set<String> paths) {
        if (node instanceof String text) {
            Expressions.Parsed parsed = Expressions.parse(text);
            for (Expressions.Segment segment : parsed.segments()) {
                if (segment instanceof Expressions.Expr expr) {
                    paths.add(expr.path());
                    for (Expressions.FilterCall call : expr.filters()) {
                        for (Expressions.Arg arg : call.args()) {
                            if (arg instanceof Expressions.PathArg path) {
                                paths.add(path.path());
                            }
                        }
                    }
                }
            }
            return;
        }
        if (node instanceof Map<?, ?> map) {
            for (Object value : map.values()) {
                collect(value, paths);
            }
            return;
        }
        if (node instanceof List<?> list) {
            for (Object item : list) {
                collect(item, paths);
            }
        }
    }

    private static Resolved resolve(String path, Map<String, Object> vars, boolean dateFilter) {
        if ("now".equals(path) && dateFilter && !vars.containsKey("now")) {
            return new Resolved(false, "now");
        }
        Object current = vars;
        boolean atRoot = true;
        boolean inResponse = false;
        boolean headerNames = false;
        int index = 0;
        while (index < path.length()) {
            if (path.charAt(index) == '.') {
                index++;
            }
            if (index >= path.length()) {
                return Resolved.MISSING;
            }
            Step step = readStep(path, index);
            if (step == null) {
                return Resolved.MISSING;
            }
            index = step.next;
            if (step.list) {
                if (!(current instanceof List<?> list) || step.index < 0 || step.index >= list.size()) {
                    return Resolved.MISSING;
                }
                current = list.get(step.index);
                headerNames = false;
                inResponse = false;
                atRoot = false;
                continue;
            }
            Object next = takeField(current, step.key, headerNames);
            if (next == ABSENT) {
                return Resolved.MISSING;
            }
            // 只有 response.headers 忽略大小写。头值本身不再按头名查找。
            boolean enteredHeaders = inResponse && "headers".equals(step.key) && next instanceof Map<?, ?>;
            boolean enteredResponse = atRoot && "response".equals(step.key) && next instanceof Map<?, ?>;
            current = next;
            headerNames = enteredHeaders;
            inResponse = enteredResponse;
            atRoot = false;
        }
        return new Resolved(false, current);
    }

    private static Step readStep(String path, int index) {
        if (path.charAt(index) == '[') {
            int cursor = index + 1;
            if (cursor < path.length() && path.charAt(cursor) == '\'') {
                Expressions.QuotedKey quoted = Expressions.readQuoted(path, cursor);
                if (quoted == null || quoted.next() >= path.length() || path.charAt(quoted.next()) != ']') {
                    return null;
                }
                return new Step(false, 0, quoted.key(), quoted.next() + 1);
            }
            int end = path.indexOf(']', cursor);
            if (end < 0) {
                return null;
            }
            try {
                int subscript = Integer.parseInt(path.substring(cursor, end));
                return new Step(true, subscript, null, end + 1);
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        int start = index;
        while (index < path.length() && path.charAt(index) != '.' && path.charAt(index) != '[') {
            index++;
        }
        return new Step(false, 0, path.substring(start, index), index);
    }

    private static Object takeField(Object current, String field, boolean headerNames) {
        if (!(current instanceof Map<?, ?> map)) {
            return ABSENT;
        }
        if (headerNames) {
            return lookupHeader(map, field);
        }
        if (!map.containsKey(field)) {
            return ABSENT;
        }
        return map.get(field);
    }

    /**
     * Exact key wins. Otherwise the key equal to the lowercased name, then a single
     * case-insensitive match. Two different casings and no lowercase key are missing,
     * so a header value is not chosen arbitrarily.
     */
    private static Object lookupHeader(Map<?, ?> map, String field) {
        if (map.containsKey(field)) {
            return map.get(field);
        }
        String folded = field.toLowerCase(Locale.ROOT);
        Object single = ABSENT;
        int matches = 0;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                continue;
            }
            if (key.equals(folded)) {
                return entry.getValue();
            }
            if (folded.equals(key.toLowerCase(Locale.ROOT))) {
                matches++;
                single = entry.getValue();
            }
        }
        return matches == 1 ? single : ABSENT;
    }

    private static final Object ABSENT = new Object();

    private record Step(boolean list, int index, String key, int next) {
    }

    private record Resolved(boolean missing, Object value) {
        private static final Resolved MISSING = new Resolved(true, null);
    }
}
