package dev.hermit.crab.engine;

import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import javax.xml.xpath.XPath;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathExpressionException;
import javax.xml.xpath.XPathFactory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.InvalidPathException;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.PathNotFoundException;

import org.jsoup.Jsoup;
import org.jsoup.helper.W3CDom;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.template.FilterRegistry;
import dev.hermit.common.template.TemplateEngine;
import dev.hermit.common.template.TemplateException;

final class Extractors {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> SELECTORS = List.of("css", "xpath", "jsonpath", "regex");
    /** {@code response} 信封上的字段。路径第一段是这些名字时，不提示作者去读 body。 */
    private static final Set<String> RESPONSE_FIELDS = Set.of("status", "body", "headers", "url", "redirect", "file");
    /**
     * 可能回溯很久的正则匹配放到这组守护线程上，调用方只等到 deadline：到点就按超时返回，
     * 账号锁由 {@code RuleEngine} 的 finally 放开。正文包成 {@link DeadlineChars}，find 读字符时
     * 也看 deadline，到点自己抛出超时并放开池槽。池没有等待队列，满了立刻按超时失败，
     * 不为每次提取新建线程。只有不含任何量词且不含反向引用的简单正则仍在调用线程上匹配。
     */
    private static final int MATCH_THREADS = 32;
    private static final ThreadPoolExecutor MATCHES = newPool(MATCH_THREADS, "hermit-regex-match");
    /**
     * CSS 的 {@code :matches*}、{@code [attr~=]} 和 JSONPath 的 {@code =~} 由 jsoup/Jayway 在内部对字符串跑正则，
     * 既不看 deadline 也不响应中断。整次选择放到这组独立的守护线程上，调用方只等到 deadline。
     * 卡住的那次选择继续占着这里的一个池槽直到自己返回，但不占 {@link #MATCHES}，
     * 不影响 regex 选择器和会话失效判定里的正则；这里满了只让这类选择立刻按超时失败。
     */
    private static final int SELECT_THREADS = 16;
    private static final ThreadPoolExecutor SELECTS = newPool(SELECT_THREADS, "hermit-regex-select");
    /** 带 {@code each} 的 regex 提取最多收集的匹配条数。 */
    static final int MAX_REGEX_MATCHES = 100_000;
    /** 工厂的查找比求值贵得多，而且不保证线程安全，所以每个线程留一个。 */
    private static final ThreadLocal<XPathFactory> XPATH_FACTORY = ThreadLocal.withInitial(XPathFactory::newInstance);
    private static final ThreadLocal<javax.xml.transform.TransformerFactory> TRANSFORMER_FACTORY =
            ThreadLocal.withInitial(javax.xml.transform.TransformerFactory::newInstance);

    private Extractors() {
    }

    static int apply(
            Map<String, Object> spec,
            Map<String, Object> vars,
            FilterRegistry filters,
            TemplateEngine templates,
            long deadlineNanos
    ) {
        return apply(spec, vars, filters, templates, deadlineNanos, false);
    }

    static int apply(
            Map<String, Object> spec,
            Map<String, Object> vars,
            FilterRegistry filters,
            TemplateEngine templates,
            long deadlineNanos,
            boolean legacyJsonPath
    ) {
        int count = 0;
        // 同一步骤里多个字段读同一份正文时共用一个来源，HTML、JSON 只解析一次。
        Sources sources = new Sources();
        for (Map.Entry<String, Object> entry : spec.entrySet()) {
            if (ConchRegistry.reservedIn(entry.getKey(), vars)) {
                throw problem("不能写入保留变量");
            }
            Map<String, Object> child = Values.map(entry.getValue());
            if (child == null) {
                throw problem("提取规格必须是映射");
            }
            Object value;
            try {
                value = extractSpec(
                        child,
                        responseSource(vars, child.get("from") == null, sources),
                        vars,
                        filters,
                        templates,
                        deadlineNanos,
                        sources,
                        legacyJsonPath);
            } catch (RuleProblem ex) {
                // 试跑失败时要能看出是哪个变量、哪条表达式没取到。
                throw problem("提取 " + entry.getKey() + " 失败：" + ex.summary);
            }
            vars.put(entry.getKey(), value);
            count += countOf(value);
        }
        return count;
    }

    private static Object extractSpec(
            Map<String, Object> spec,
            Source inherited,
            Map<String, Object> vars,
            FilterRegistry filters,
            TemplateEngine templates,
            long deadlineNanos,
            Sources sources,
            boolean legacyJsonPath
    ) {
        Source source = spec.get("from") == null
                ? inherited
                : sourceFrom(Values.text(spec.get("from")), vars, templates, sources);
        String kind = selectorKind(spec);
        String selector = Values.text(spec.get(kind));
        String where = label(kind) + " " + clip(selector);
        List<Source> matches;
        boolean pathMissing = false;
        try {
            matches = select(kind, selector, spec, source, deadlineNanos, legacyJsonPath);
        } catch (PathMissing ignored) {
            matches = List.of();
            pathMissing = true;
        } catch (RuleProblem ex) {
            throw problem(ex.summary + "（" + where + "）");
        }
        if (spec.get("each") != null) {
            Integer min = Values.integerOrNull(spec.get("min"));
            if (min != null && matches.size() < min) {
                throw problem(withHint(
                        where + " 匹配 " + matches.size() + " 条，少于 " + min + " 条", selector, source));
            }
            Map<String, Object> children = Values.map(spec.get("each"));
            if (children == null) {
                throw problem("each 必须是映射");
            }
            ArrayList<Object> rows = new ArrayList<>();
            for (Source match : matches) {
                LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                for (Map.Entry<String, Object> entry : children.entrySet()) {
                    Map<String, Object> child = Values.map(entry.getValue());
                    if (child == null) {
                        throw problem("子规格必须是映射");
                    }
                    row.put(entry.getKey(), extractSpec(
                            child, match, vars, filters, templates, deadlineNanos, sources, legacyJsonPath));
                }
                rows.add(Collections.unmodifiableMap(row));
            }
            return List.copyOf(rows);
        }
        if (matches.isEmpty()) {
            if (optionalFlag(spec.get("optional"))) {
                return applyFilter(spec, null, vars, filters, templates);
            }
            throw problem(missSummary(where, selector, source, pathMissing));
        }
        Object value = scalar(matches.get(0), spec);
        return applyFilter(spec, value, vars, filters, templates);
    }

    private static Object applyFilter(
            Map<String, Object> spec,
            Object value,
            Map<String, Object> vars,
            FilterRegistry filters,
            TemplateEngine templates
    ) {
        if (spec.get("filter") == null) {
            return value;
        }
        try {
            return FilterChain.apply(filters, templates, Values.text(spec.get("filter")), value, vars);
        } catch (TemplateException ex) {
            throw problem(filterFailure(ex));
        }
    }

    private static String selectorKind(Map<String, Object> spec) {
        String kind = null;
        for (String candidate : SELECTORS) {
            if (spec.get(candidate) != null) {
                if (kind != null) {
                    throw problem("提取规格必须且只能有一种选择器");
                }
                kind = candidate;
            }
        }
        if (kind == null) {
            throw problem("提取规格必须且只能有一种选择器");
        }
        return kind;
    }

    private static List<Source> select(
            String kind,
            String selector,
            Map<String, Object> spec,
            Source source,
            long deadlineNanos,
            boolean legacyJsonPath
    ) {
        boolean xml = resolveXmlMode(spec, source);
        boolean forEach = spec.get("each") != null;
        return switch (kind) {
            case "css" -> cssRunsRegex(selector)
                    ? boundedRegexSelect(() -> css(selector, source, xml), deadlineNanos, "extract")
                    : css(selector, source, xml);
            case "xpath" -> xpath(selector, source, xml);
            case "jsonpath" -> jsonPathRunsRegex(selector)
                    ? boundedRegexSelect(
                            () -> jsonpath(selector, source, forEach, legacyJsonPath), deadlineNanos, "extract")
                    : jsonpath(selector, source, forEach, legacyJsonPath);
            case "regex" -> regex(selector, spec, source, forEach, deadlineNanos);
            default -> throw problem("提取规格必须且只能有一种选择器");
        };
    }

    private static boolean resolveXmlMode(Map<String, Object> spec, Source source) {
        Object parse = spec.get("parse");
        if (parse == null) {
            return source.xmlOrigin;
        }
        String mode = Values.text(parse);
        if ("xml".equals(mode)) {
            return true;
        }
        if ("html".equals(mode)) {
            return false;
        }
        throw problem("parse 只允许 html 或 xml");
    }

    private static List<Source> css(String selector, Source source, boolean xml) {
        try {
            List<Element> elements;
            if (source.element != null) {
                // :matchText 会把文本节点替换成合成元素，克隆后再查，不动父文档和同行的其它字段。
                Element target = rewritesDocument(selector) ? source.element.clone() : source.element;
                elements = target.select(selector);
            } else if (rewritesDocument(selector)) {
                // :matchText 会往文档里插入合成元素，不能落在各字段共用的那一份上。
                elements = (xml ? Jsoup.parse(source.text(), "", Parser.xmlParser()) : Jsoup.parse(source.text()))
                        .select(selector);
            } else {
                elements = (xml ? source.xmlDocument() : source.document()).select(selector);
            }
            ArrayList<Source> matches = new ArrayList<>();
            for (Element element : elements) {
                matches.add(Source.element(element, xml));
            }
            return matches;
        } catch (IllegalArgumentException | IllegalStateException ex) {
            // jsoup 1.23 的 SelectorParseException 继承 IllegalStateException。句子只用短原因，
            // 不附解析器原文：原文会再写一遍选择器，极端情况下也可能带上片段。
            throw problem("选择器无法解析");
        }
    }

    /** jsoup 把 {@code :matches}、{@code :matchesOwn}、{@code :matchesWholeText}、{@code :matchesWholeOwnText} 和 {@code [attr~=]} 当正则执行。 */
    static boolean cssRunsRegex(String selector) {
        String normalized = unescapeCss(selector).toLowerCase(Locale.ROOT);
        return normalized.contains(":matches") || normalized.contains("~=");
    }

    /** Jayway 过滤器里的 {@code =~} 是正则匹配。 */
    static boolean jsonPathRunsRegex(String selector) {
        return selector != null && selector.contains("=~");
    }

    static boolean rewritesDocument(String selector) {
        return unescapeCss(selector).toLowerCase(Locale.ROOT).contains(":matchtext");
    }

    /** 解码 CSS 反斜杠转义（如 {@code \m}、{@code \6d }），防止绕过正则池和文档克隆守卫。 */
    private static String unescapeCss(String selector) {
        if (selector == null || selector.indexOf('\\') < 0) {
            return selector == null ? "" : selector;
        }
        StringBuilder out = new StringBuilder(selector.length());
        int n = selector.length();
        for (int i = 0; i < n; ) {
            char c = selector.charAt(i);
            if (c != '\\' || i + 1 >= n) {
                out.append(c);
                i++;
                continue;
            }
            int j = i + 1;
            int codePoint = 0;
            int hexDigits = 0;
            while (j < n && hexDigits < 6) {
                int digit = Character.digit(selector.charAt(j), 16);
                if (digit < 0) {
                    break;
                }
                codePoint = (codePoint << 4) | digit;
                j++;
                hexDigits++;
            }
            if (hexDigits > 0) {
                if (j < n) {
                    char ws = selector.charAt(j);
                    if (ws == '\r' && j + 1 < n && selector.charAt(j + 1) == '\n') {
                        j += 2;
                    } else if (ws == ' ' || ws == '\t' || ws == '\n' || ws == '\r' || ws == '\f') {
                        j++;
                    }
                }
                if (codePoint == 0 || codePoint > Character.MAX_CODE_POINT
                        || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)) {
                    out.append('\uFFFD');
                } else {
                    out.appendCodePoint(codePoint);
                }
                i = j;
            } else {
                out.append(selector.charAt(i + 1));
                i += 2;
            }
        }
        return out.toString();
    }

    private static List<Source> xpath(String selector, Source source, boolean xml) {
        try {
            XPath xpath = XPATH_FACTORY.get().newXPath();
            NodeList nodes = (NodeList) xpath.evaluate(
                    selector, xml ? source.xmlDom() : source.dom(), XPathConstants.NODESET);
            ArrayList<Source> matches = new ArrayList<>();
            for (int i = 0; i < nodes.getLength(); i++) {
                matches.add(Source.node(nodes.item(i), xml));
            }
            return matches;
        } catch (XPathExpressionException ex) {
            throw problem(xpathYieldsValue(selector, xml ? source.xmlDom() : source.dom())
                    ? "XPath 结果必须是节点集"
                    : "XPath 无法解析");
        }
    }

    /** count()、string()、concat() 这类合法表达式按节点集求值会失败，按字符串能求值。 */
    private static boolean xpathYieldsValue(String selector, Object dom) {
        try {
            XPATH_FACTORY.get().newXPath().evaluate(selector, dom, XPathConstants.STRING);
            return true;
        } catch (XPathExpressionException | RuntimeException ex) {
            return false;
        }
    }

    private static List<Source> jsonpath(String selector, Source source, boolean forEach, boolean legacyJsonPath) {
        JsonPath compiled;
        try {
            compiled = JsonPath.compile(selector);
        } catch (InvalidPathException ex) {
            throw problem("JSON 路径无法解析");
        }
        Object read;
        try {
            if (source.json != null) {
                // 函数（append 等）会就地改对象或数组；带括号的表达式先序列化成独立副本，不动共享 JSON 和 vars。
                if (selector.indexOf('(') >= 0 && (source.json instanceof Map<?, ?> || source.json instanceof List<?>)) {
                    read = compiled.read(JSON.writeValueAsString(source.json));
                } else {
                    read = compiled.read(source.json);
                }
            } else {
                DocumentContext shared = source.jsonContext();
                // 函数（append 等）会就地改数组，带括号的表达式各读各的一份。
                read = selector.indexOf('(') < 0 ? shared.read(compiled) : compiled.read(source.text());
            }
        } catch (PathNotFoundException ex) {
            throw new PathMissing();
        } catch (InvalidPathException ex) {
            throw problem("JSON 路径无法解析");
        } catch (JsonProcessingException | RuntimeException ex) {
            throw problem("响应不是 JSON");
        }
        boolean expand;
        if (legacyJsonPath) {
            // 低于 1.18.0 的存量包保持原有展开判定，不改变已发布规则的数组/each 行为。
            expand = selector.contains("*")
                    || selector.contains("..")
                    || selector.contains("[?")
                    || selector.contains("[,");
        } else if (forEach) {
            // 1.18.0+ 配合 each 时，只要结果是数组（含 $.items、$.items[0:2]、$.items[0,1] 等）均逐条展开。
            expand = true;
        } else {
            // 1.18.0+ 不带 each 时，切片 [0:2] 与索引联合 [0,1] 保留完整数组，仅通配/递归/过滤展开取首项。
            expand = !compiled.isDefinite() && hasUnpackOperator(compiled.getPath());
        }
        if (expand && read instanceof List<?> list) {
            ArrayList<Source> matches = new ArrayList<>(list.size());
            for (Object item : list) {
                matches.add(Source.json(item));
            }
            return matches;
        }
        return List.of(Source.json(read));
    }

    /**
     * 检查 Jayway 规范化路径在引号之外是否包含通配（{@code *}）、递归扫描（{@code ..}）或过滤谓词（{@code [?}）。
     * 切片（{@code [0:2]}）与多索引联合（{@code [0,1]}）不含这些运算符，不带 {@code each} 时保留完整数组。
     */
    private static boolean hasUnpackOperator(String canonicalPath) {
        if (canonicalPath == null) {
            return false;
        }
        char quote = 0;
        for (int i = 0; i < canonicalPath.length(); i++) {
            char c = canonicalPath.charAt(i);
            if (quote != 0) {
                if (c == '\\' && i + 1 < canonicalPath.length()) {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                continue;
            }
            if (c == '*') {
                return true;
            }
            if (c == '.' && i + 1 < canonicalPath.length() && canonicalPath.charAt(i + 1) == '.') {
                return true;
            }
            if (c == '[' && i + 1 < canonicalPath.length() && canonicalPath.charAt(i + 1) == '?') {
                return true;
            }
        }
        return false;
    }

    private static List<Source> regex(
            String selector,
            Map<String, Object> spec,
            Source source,
            boolean forEach,
            long deadlineNanos
    ) {
        Pattern pattern;
        try {
            pattern = Pattern.compile(selector);
        } catch (PatternSyntaxException ex) {
            throw problem("正则无法解析");
        }
        int group = spec.get("group") == null ? 1 : Values.integer(spec.get("group"), 1);
        String text = source.text();
        // 不带 each 只用第一条，取到就停，不为整篇正文的匹配逐条建对象。
        boolean firstOnly = !forEach;
        if (RegexShape.callerSafe(selector)) {
            return scan(pattern, group, text, deadlineNanos, firstOnly);
        }
        ensureDeadline(deadlineNanos, "extract");
        return bounded(
                MATCHES,
                () -> scan(pattern, group, new DeadlineChars(text, deadlineNanos, "extract"), deadlineNanos, firstOnly),
                deadlineNanos,
                "extract");
    }

    /** 供测试断言正则是否允许直接在调用线程执行。 */
    static boolean callerSafeRegex(String selector) {
        return RegexShape.callerSafe(selector);
    }

    /** 按与提取步骤相同的超时与回溯保护判断正则是否命中正文。 */
    static boolean regexFind(String selector, String text, long deadlineNanos) {
        Pattern pattern;
        try {
            pattern = Pattern.compile(selector);
        } catch (PatternSyntaxException ex) {
            throw problem("正则无法解析");
        }
        String input = text == null ? "" : text;
        if (RegexShape.callerSafe(selector)) {
            ensureDeadline(deadlineNanos, "request");
            boolean matched = pattern.matcher(input).find();
            ensureDeadline(deadlineNanos, "request");
            return matched;
        }
        ensureDeadline(deadlineNanos, "request");
        return bounded(MATCHES, () -> {
            ensureDeadline(deadlineNanos, "request");
            boolean matched = pattern.matcher(new DeadlineChars(input, deadlineNanos, "request")).find();
            ensureDeadline(deadlineNanos, "request");
            return matched;
        }, deadlineNanos, "request");
    }

    /** 在 {@link #SELECTS} 上执行会由 jsoup/Jayway 内部跑正则的选择，调用方最多等到 deadline。 */
    static <T> T boundedRegexSelect(Callable<T> work, long deadlineNanos, String stepType) {
        ensureDeadline(deadlineNanos, stepType);
        return bounded(SELECTS, () -> {
            ensureDeadline(deadlineNanos, stepType);
            return work.call();
        }, deadlineNanos, stepType);
    }

    private static List<Source> scan(Pattern pattern, int group, CharSequence text, long deadlineNanos, boolean firstOnly) {
        ensureDeadline(deadlineNanos, "extract");
        Matcher matcher = pattern.matcher(text);
        ArrayList<Source> matches = new ArrayList<>();
        while (matcher.find()) {
            // 一次 find 返回之后再看时间。池上的 find 读字符时也看 deadline。
            ensureDeadline(deadlineNanos, "extract");
            if (group < 0 || group > matcher.groupCount()) {
                throw problem("这个正则没有第 " + group + " 组");
            }
            if (matches.size() >= MAX_REGEX_MATCHES) {
                throw problem("正则匹配超过 " + MAX_REGEX_MATCHES + " 条");
            }
            String captured = matcher.group(group);
            matches.add(Source.text(captured == null ? "" : captured));
            if (firstOnly) {
                break;
            }
        }
        ensureDeadline(deadlineNanos, "extract");
        return matches;
    }

    private static <T> T bounded(ThreadPoolExecutor pool, Callable<T> work, long deadlineNanos, String stepType) {
        Future<T> pending;
        try {
            pending = pool.submit(work);
        } catch (RejectedExecutionException ex) {
            throw new DeadlineExceeded(-1, stepType, List.of());
        }
        long left = Math.max(0, deadlineNanos - System.nanoTime());
        try {
            return pending.get(left, TimeUnit.NANOSECONDS);
        } catch (TimeoutException ex) {
            // 不使用 Thread.stop。正则 find 读 DeadlineChars 时会自己停下；jsoup/Jayway 内部的正则只能等它返回。
            pending.cancel(true);
            throw new DeadlineExceeded(-1, stepType, List.of());
        } catch (InterruptedException ex) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new DeadlineExceeded(-1, stepType, List.of());
        } catch (ExecutionException ex) {
            throw unwrap(ex);
        }
    }

    /**
     * 每读若干个字符看一次 deadline 和中断，回溯中的 {@code Matcher.find} 因此能在到点后自己抛出超时，
     * 不再无限占着匹配线程和 CPU。
     */
    private static final class DeadlineChars implements CharSequence {

        private static final int CHECK_EVERY = 1 << 10;

        private final String text;
        private final long deadlineNanos;
        private final String stepType;
        private int reads;

        private DeadlineChars(String text, long deadlineNanos, String stepType) {
            this.text = text;
            this.deadlineNanos = deadlineNanos;
            this.stepType = stepType;
        }

        @Override
        public int length() {
            return text.length();
        }

        @Override
        public char charAt(int index) {
            if ((++reads & (CHECK_EVERY - 1)) == 0
                    && (System.nanoTime() >= deadlineNanos || Thread.currentThread().isInterrupted())) {
                throw new DeadlineExceeded(-1, stepType, List.of());
            }
            return text.charAt(index);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return text.substring(start, end);
        }

        @Override
        public String toString() {
            return text;
        }
    }

    private static void ensureDeadline(long deadlineNanos, String stepType) {
        if (System.nanoTime() >= deadlineNanos) {
            throw new DeadlineExceeded(-1, stepType, List.of());
        }
    }

    private static RuntimeException unwrap(ExecutionException ex) {
        Throwable cause = ex.getCause();
        if (cause instanceof DeadlineExceeded exceeded) {
            return exceeded;
        }
        if (cause instanceof RuleProblem problem) {
            return problem;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        return new IllegalStateException(cause);
    }

    private static ThreadPoolExecutor newPool(int threads, String name) {
        return new ThreadPoolExecutor(
                threads,
                threads,
                0L,
                TimeUnit.MILLISECONDS,
                new SynchronousQueue<>(),
                runnable -> {
                    Thread thread = new Thread(runnable, name);
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static Object scalar(Source match, Map<String, Object> spec) {
        String attr = spec.get("attr") == null ? null : Values.text(spec.get("attr"));
        boolean html = Values.bool(spec.get("html"), false);
        if (attr != null && html) {
            throw problem("attr 与 html 不能同时使用");
        }
        if (match.element != null) {
            if (html) {
                return match.element.html();
            }
            if (attr != null) {
                return match.element.attr(attr);
            }
            return match.element.text();
        }
        if (match.node != null) {
            if (html) {
                return innerXml(match.node);
            }
            if (attr != null && match.node instanceof org.w3c.dom.Element element) {
                return element.getAttribute(attr);
            }
            return normalize(match.node.getTextContent());
        }
        if (match.json != null && attr == null && !html) {
            return match.json;
        }
        return match.text == null ? "" : match.text;
    }

    private static Source responseSource(Map<String, Object> vars, boolean required, Sources sources) {
        if (!required) {
            return Source.text("");
        }
        Object response = vars.get("response");
        if (!(response instanceof Map<?, ?> map) || !map.containsKey("body")) {
            throw problem("没有响应");
        }
        Object body = map.get("body");
        return sources.text(body == null ? "" : String.valueOf(body));
    }

    private static Source sourceFrom(String name, Map<String, Object> vars, TemplateEngine templates, Sources sources) {
        Object value;
        if (vars.containsKey(name)) {
            value = vars.get(name);
        } else if (name != null && (name.indexOf('.') >= 0 || name.indexOf('[') >= 0)) {
            TemplateEngine.Lookup lookup = templates.lookupPath(name, vars);
            if (!lookup.found()) {
                throw problem(missingSource(name));
            }
            value = lookup.value();
        } else {
            throw problem(missingSource(name));
        }
        if (value == null) {
            return Source.text("");
        }
        if (value instanceof String text) {
            return sources.text(text);
        }
        if (value instanceof Map<?, ?> || value instanceof List<?>) {
            return Source.json(value);
        }
        return Source.text(String.valueOf(value));
    }

    private static int countOf(Object value) {
        if (value instanceof List<?> list) {
            return list.size();
        }
        return value == null ? 0 : 1;
    }

    private static String innerXml(Node node) {
        StringBuilder builder = new StringBuilder();
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            builder.append(outerXml(children.item(i)));
        }
        return builder.toString();
    }

    private static String outerXml(Node node) {
        try {
            javax.xml.transform.Transformer transformer = TRANSFORMER_FACTORY.get().newTransformer();
            transformer.setOutputProperty(javax.xml.transform.OutputKeys.OMIT_XML_DECLARATION, "yes");
            StringWriter writer = new StringWriter();
            transformer.transform(
                    new javax.xml.transform.dom.DOMSource(node),
                    new javax.xml.transform.stream.StreamResult(writer));
            return writer.toString();
        } catch (javax.xml.transform.TransformerException ex) {
            return node.getTextContent() == null ? "" : node.getTextContent();
        }
    }

    private static String normalize(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("\\s+", " ").trim();
    }

    private static String label(String kind) {
        return switch (kind) {
            case "css" -> "CSS 选择器";
            case "xpath" -> "XPath";
            case "jsonpath" -> "JSON 路径";
            case "regex" -> "正则";
            default -> kind;
        };
    }

    /**
     * 确定路径没有取到，和不定路径一条都没匹配到，对外不是同一句。
     * {@code optional} 仍把这两种都当成 0 条。
     */
    private static String missSummary(String where, String selector, Source source, boolean pathMissing) {
        String summary = pathMissing ? "JSON 路径没有取到（" + where + "）" : where + " 匹配 0 条";
        return withHint(summary, selector, source);
    }

    /**
     * 来源是带 {@code body} 的对象，路径第一段又不是信封字段时，作者多半把信封当成了正文。
     * 只追加固定短句，不打印对象。
     */
    private static String withHint(String summary, String selector, Source source) {
        if (!bodySourceHint(selector, source)) {
            return summary;
        }
        return summary + "，来源是对象，正文在 body";
    }

    private static boolean bodySourceHint(String selector, Source source) {
        if (!(source.json instanceof Map<?, ?> map) || !map.containsKey("body")) {
            return false;
        }
        String key = rootProperty(selector);
        return key != null && !RESPONSE_FIELDS.contains(key);
    }

    /** {@code $.items}、{@code $['items']}、{@code $..items} 的第一段。认不出来就返回 null。 */
    private static String rootProperty(String selector) {
        if (selector == null) {
            return null;
        }
        int index = 0;
        int length = selector.length();
        while (index < length && selector.charAt(index) <= ' ') {
            index++;
        }
        if (index >= length || selector.charAt(index) != '$') {
            return null;
        }
        index++;
        if (index < length && selector.charAt(index) == '.') {
            index++;
            if (index < length && selector.charAt(index) == '.') {
                index++;
            }
        }
        if (index >= length) {
            return null;
        }
        char current = selector.charAt(index);
        if (current == '[') {
            index++;
            while (index < length && selector.charAt(index) <= ' ') {
                index++;
            }
            if (index >= length) {
                return null;
            }
            char quote = selector.charAt(index);
            if (quote != '\'' && quote != '"') {
                return null;
            }
            int end = selector.indexOf(quote, index + 1);
            if (end <= index + 1) {
                return null;
            }
            return selector.substring(index + 1, end);
        }
        if (!Character.isLetter(current) && current != '_') {
            return null;
        }
        int start = index;
        index++;
        while (index < length) {
            char part = selector.charAt(index);
            if (!Character.isLetterOrDigit(part) && part != '_') {
                break;
            }
            index++;
        }
        return selector.substring(start, index);
    }

    private static boolean optionalFlag(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof String text) {
            if ("true".equalsIgnoreCase(text)) {
                return true;
            }
            if ("false".equalsIgnoreCase(text)) {
                return false;
            }
        }
        throw problem("optional 必须是 true 或 false");
    }

    private static String filterFailure(TemplateException ex) {
        String message = ex.getMessage();
        if (message == null || message.isBlank()) {
            return "过滤器失败";
        }
        return message;
    }

    /**
     * 只回显像变量名的短名字。{@code from} 会先被模板渲染，渲染结果若是正文就不能写进错误。
     */
    private static String missingSource(String name) {
        if (name != null && name.length() <= 80 && identifierLike(name)) {
            return "来源变量 " + name + " 不存在";
        }
        return "来源变量不存在";
    }

    private static boolean identifierLike(String name) {
        if (name.isEmpty()) {
            return false;
        }
        int first = name.codePointAt(0);
        if (!Character.isLetter(first) && first != '_') {
            return false;
        }
        for (int index = Character.charCount(first); index < name.length(); ) {
            int point = name.codePointAt(index);
            if (!(Character.isLetterOrDigit(point) || point == '_' || point == '.')) {
                return false;
            }
            index += Character.charCount(point);
        }
        return true;
    }

    /** 规则里写的表达式，太长时截断，免得一条报错占满屏。 */
    private static String clip(String selector) {
        if (selector == null) {
            return "";
        }
        return selector.length() <= 80 ? selector : selector.substring(0, 80) + "…";
    }

    private static RuleProblem problem(String summary) {
        return new RuleProblem(ErrorCode.RULE_MISMATCH, summary, null, null, null);
    }

    /**
     * 分不清会不会在一次 find 里耗过 deadline 时，交给带超时的匹配。
     * 含任意量词（包括单量词，如 {@code .*X} 在长正文上可能以 O(N^2) 阻塞）或反向引用的正则，都走线程池。
     */
    private static final class RegexShape {

        private final String pattern;
        private int index;

        private RegexShape(String pattern) {
            this.pattern = pattern;
        }

        private static boolean callerSafe(String pattern) {
            try {
                RegexShape shape = new RegexShape(pattern);
                Shape node = shape.parseAlt();
                if (shape.index != pattern.length()) {
                    return false;
                }
                return node.quantifiers == 0 && !node.risky;
            } catch (RuntimeException ex) {
                return false;
            }
        }

        private Shape parseAlt() {
            Shape node = parseSeq();
            if (index < pattern.length() && pattern.charAt(index) == '|') {
                index++;
                return Shape.alt(node, parseAlt());
            }
            return node;
        }

        private Shape parseSeq() {
            Shape node = Shape.LEAF;
            while (index < pattern.length()) {
                char current = pattern.charAt(index);
                if (current == '|' || current == ')') {
                    break;
                }
                node = Shape.seq(node, maybeQuantify(parseAtom()));
            }
            return node;
        }

        private Shape parseAtom() {
            if (index >= pattern.length()) {
                throw fail();
            }
            char current = pattern.charAt(index);
            if (current == '\\') {
                return escape();
            }
            if (current == '[') {
                skipClass();
                return Shape.LEAF;
            }
            if (current == '(') {
                return group();
            }
            if (current == '.' || current == '^' || current == '$') {
                index++;
                return Shape.LEAF;
            }
            if (current == '*' || current == '+' || current == '?' || current == '{'
                    || current == ')' || current == '|') {
                throw fail();
            }
            index++;
            return Shape.LEAF;
        }

        private Shape group() {
            index++;
            if (index < pattern.length() && pattern.charAt(index) == '?') {
                index++;
                if (index >= pattern.length()) {
                    throw fail();
                }
                char kind = pattern.charAt(index);
                if (kind == '#') {
                    index++;
                    int end = pattern.indexOf(')', index);
                    if (end < 0) {
                        throw fail();
                    }
                    index = end + 1;
                    return Shape.LEAF;
                }
                if (kind == '<' || kind == '\'') {
                    return namedOrLookbehind();
                }
                if (kind == ':' || kind == '=' || kind == '!' || kind == '>') {
                    index++;
                    return close(parseAlt());
                }
                boolean extended = false;
                while (index < pattern.length()) {
                    char flag = pattern.charAt(index);
                    if ("imsdUux-".indexOf(flag) < 0) {
                        break;
                    }
                    if (flag == 'x') {
                        extended = true;
                    }
                    index++;
                }
                if (extended) {
                    throw fail();
                }
                if (index < pattern.length() && pattern.charAt(index) == ':') {
                    index++;
                    return close(parseAlt());
                }
                if (index < pattern.length() && pattern.charAt(index) == ')') {
                    index++;
                    return Shape.LEAF;
                }
                throw fail();
            }
            return close(parseAlt());
        }

        private Shape namedOrLookbehind() {
            char quote = pattern.charAt(index);
            index++;
            if (quote == '<' && index < pattern.length()
                    && (pattern.charAt(index) == '=' || pattern.charAt(index) == '!')) {
                index++;
                return close(parseAlt());
            }
            char end = quote == '<' ? '>' : '\'';
            int closeAt = pattern.indexOf(end, index);
            if (closeAt < 0) {
                throw fail();
            }
            index = closeAt + 1;
            return close(parseAlt());
        }

        private Shape close(Shape inner) {
            if (index >= pattern.length() || pattern.charAt(index) != ')') {
                throw fail();
            }
            index++;
            return inner;
        }

        private Shape maybeQuantify(Shape atom) {
            if (index >= pattern.length()) {
                return atom;
            }
            char current = pattern.charAt(index);
            if (current != '*' && current != '+' && current != '?' && current != '{') {
                return atom;
            }
            if (current == '{') {
                if (!consumeBrace()) {
                    throw fail();
                }
            } else {
                index++;
            }
            boolean possessive = false;
            if (index < pattern.length() && pattern.charAt(index) == '+') {
                possessive = true;
                index++;
            } else if (index < pattern.length() && pattern.charAt(index) == '?') {
                index++;
            }
            if (index < pattern.length() && (pattern.charAt(index) == '+' || pattern.charAt(index) == '?')) {
                throw fail();
            }
            if (possessive) {
                return new Shape(atom.quantifiers + 1, atom.alternation, atom.risky);
            }
            boolean nested = atom.quantifiers > 0 || atom.alternation || atom.risky;
            return new Shape(atom.quantifiers + 1, atom.alternation, nested);
        }

        private boolean consumeBrace() {
            int start = index;
            index++;
            if (index >= pattern.length() || !Character.isDigit(pattern.charAt(index))) {
                index = start;
                return false;
            }
            while (index < pattern.length() && Character.isDigit(pattern.charAt(index))) {
                index++;
            }
            if (index < pattern.length() && pattern.charAt(index) == ',') {
                index++;
                while (index < pattern.length() && Character.isDigit(pattern.charAt(index))) {
                    index++;
                }
            }
            if (index < pattern.length() && pattern.charAt(index) == '}') {
                index++;
                return true;
            }
            index = start;
            return false;
        }

        private Shape escape() {
            index++;
            if (index >= pattern.length()) {
                throw fail();
            }
            char current = pattern.charAt(index++);
            if (current >= '1' && current <= '9') {
                return Shape.RISKY;
            }
            if (current == 'Q') {
                int end = pattern.indexOf("\\E", index);
                if (end < 0) {
                    index = pattern.length();
                } else {
                    index = end + 2;
                }
                return Shape.LEAF;
            }
            if ((current == 'p' || current == 'P' || current == 'x' || current == 'u')
                    && index < pattern.length() && pattern.charAt(index) == '{') {
                int end = pattern.indexOf('}', index);
                if (end < 0) {
                    throw fail();
                }
                index = end + 1;
                return Shape.LEAF;
            }
            if (current == 'k') {
                if (index < pattern.length()) {
                    char quote = pattern.charAt(index);
                    if (quote == '<' || quote == '\'') {
                        char end = quote == '<' ? '>' : '\'';
                        int closeAt = pattern.indexOf(end, index + 1);
                        if (closeAt < 0) {
                            throw fail();
                        }
                        index = closeAt + 1;
                    }
                }
                return Shape.RISKY;
            }
            return Shape.LEAF;
        }

        private void skipClass() {
            index++;
            if (index < pattern.length() && pattern.charAt(index) == '^') {
                index++;
            }
            if (index < pattern.length() && pattern.charAt(index) == ']') {
                index++;
            }
            while (index < pattern.length()) {
                char current = pattern.charAt(index);
                if (current == '\\') {
                    index += 2;
                    continue;
                }
                index++;
                if (current == ']') {
                    return;
                }
                if (current == '[') {
                    index--;
                    skipClass();
                }
            }
            throw fail();
        }

        private static IllegalArgumentException fail() {
            return new IllegalArgumentException("regex shape");
        }
    }

    private record Shape(int quantifiers, boolean alternation, boolean risky) {
        private static final Shape LEAF = new Shape(0, false, false);
        private static final Shape RISKY = new Shape(0, false, true);

        private static Shape seq(Shape left, Shape right) {
            return new Shape(
                    left.quantifiers + right.quantifiers,
                    left.alternation || right.alternation,
                    left.risky || right.risky);
        }

        private static Shape alt(Shape left, Shape right) {
            return new Shape(
                    Math.max(left.quantifiers, right.quantifiers),
                    true,
                    left.risky || right.risky);
        }
    }

    /** 确定的 JSON 路径没有取到。不是 {@link RuleProblem}，这样 {@code optional} 仍能把它当成 0 条。 */
    private static final class PathMissing extends RuntimeException {
        private PathMissing() {
        }
    }

    /** 一次 extract 步骤里按文本内容复用来源。变量中途被改写时文本不同，拿到的是另一个来源。 */
    private static final class Sources {
        private final Map<String, Source> byText = new java.util.HashMap<>();

        private Source text(String text) {
            return byText.computeIfAbsent(text, Source::text);
        }
    }

    private static final class Source {
        private final String text;
        private final Element element;
        private final Node node;
        private final Object json;
        private final boolean xmlOrigin;
        /** 下面几项是解析结果的缓存，只读不改；解析失败不缓存，下次照样报同一个错。 */
        private org.jsoup.nodes.Document document;
        private org.w3c.dom.Document dom;
        private org.jsoup.nodes.Document xmlDocument;
        private org.w3c.dom.Document xmlDom;
        private DocumentContext jsonContext;

        private org.jsoup.nodes.Document document() {
            if (document == null) {
                document = Jsoup.parse(element != null ? element.outerHtml() : text());
            }
            return document;
        }

        private org.w3c.dom.Document dom() {
            if (dom == null) {
                dom = new W3CDom().namespaceAware(false).fromJsoup(document());
            }
            return dom;
        }

        private org.jsoup.nodes.Document xmlDocument() {
            if (xmlDocument == null) {
                xmlDocument = Jsoup.parse(element != null ? element.outerHtml() : text(), "", Parser.xmlParser());
            }
            return xmlDocument;
        }

        private org.w3c.dom.Document xmlDom() {
            if (xmlDom == null) {
                xmlDom = new W3CDom().namespaceAware(false).fromJsoup(xmlDocument());
            }
            return xmlDom;
        }

        /** 先用 Jackson 判定是不是 JSON，再交给 JsonPath 自己解析，和逐字段解析时的结果一致。 */
        private DocumentContext jsonContext() {
            if (jsonContext == null) {
                String body = text();
                try {
                    JSON.readTree(body);
                } catch (JsonProcessingException ex) {
                    throw problem("响应不是 JSON");
                }
                jsonContext = JsonPath.parse(body);
            }
            return jsonContext;
        }

        private Source(String text, Element element, Node node, Object json, boolean xmlOrigin) {
            this.text = text;
            this.element = element;
            this.node = node;
            this.json = json;
            this.xmlOrigin = xmlOrigin;
        }

        private static Source text(String text) {
            return new Source(text, null, null, null, false);
        }

        private static Source element(Element element, boolean xmlOrigin) {
            return new Source(null, element, null, null, xmlOrigin);
        }

        private static Source node(Node node, boolean xmlOrigin) {
            return new Source(null, null, node, null, xmlOrigin);
        }

        private static Source json(Object json) {
            return new Source(null, null, null, json, false);
        }

        private String text() {
            if (text != null) {
                return text;
            }
            if (element != null) {
                return element.outerHtml();
            }
            if (node != null) {
                return outerXml(node);
            }
            if (json instanceof String string) {
                return string;
            }
            if (json != null) {
                try {
                    return JSON.writeValueAsString(json);
                } catch (JsonProcessingException ex) {
                    return String.valueOf(json);
                }
            }
            return "";
        }
    }
}
