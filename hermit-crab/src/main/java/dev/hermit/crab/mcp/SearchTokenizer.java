package dev.hermit.crab.mcp;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 纯 Java 中英文混合分词器（零外部依赖）。
 * <ul>
 *   <li>NFKC 归一化：统一全角字母、数字与空白。</li>
 *   <li>拉丁字母/数字：按非字母数字分隔，再按驼峰与大写缩写边界切分（如 {@code listLeaveRequests}、{@code getHTTPUrl}、{@code OAuthToken}）。</li>
 *   <li>汉字（Han）：长度 ≥ 2 生成重叠 2-gram，单字片段保留单字。</li>
 *   <li>查询端轻量口语虚词过滤：仅在查询同时含有效业务词时移除，避免误杀纯短词查询。</li>
 * </ul>
 */
final class SearchTokenizer {
    static final int MAX_CLAUSES = 16;
    static final int MAX_QUERY_TOKENS = 64;

    private static final Set<String> QUERY_FILLERS = Set.of(
            // 中文常见口语虚词 2-gram（不放「查询」「查看」「全部」「获取」等能力高频实词，交给 BM25F IDF 处理）
            "帮我", "请问", "一下", "想要", "我想", "给我", "能否", "可否", "怎么", "如何", "什么",
            "这个", "那个", "这里", "那里", "谢谢", "麻烦", "可以", "我们", "你们", "他们",
            "关于", "有关", "以及", "或者", "并且", "而且", "但是", "如果", "时候", "东西", "事情",
            // 英文常见提问虚词
            "please", "help", "want", "need", "how", "what", "the", "a", "an", "to", "for",
            "of", "in", "on", "my", "me", "is", "are", "can", "could", "would", "do", "does",
            "with", "and", "or"
    );

    private SearchTokenizer() {
    }

    record QueryClause(String rawNormalized, List<String> tokens) {
    }

    record QuerySpec(String normalizedRaw, List<QueryClause> clauses, List<String> allTokens) {
        boolean isEmpty() {
            return allTokens.isEmpty();
        }
    }

    /** NFKC 归一化 + 转小写 + 折叠首尾空白，用于精确匹配和短语子串匹配。 */
    static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).strip();
    }

    static boolean isHan(int codePoint) {
        return Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN;
    }

    static boolean isSingleHanToken(String token) {
        return token != null && !token.isEmpty()
                && token.codePointCount(0, token.length()) == 1
                && isHan(token.codePointAt(0));
    }

    /** 将文档字段或子句切分为 token 序列（保留重复以供 TF 计算）。 */
    static List<String> tokenizeText(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC);
        ArrayList<String> tokens = new ArrayList<>();
        StringBuilder hanRun = new StringBuilder();
        StringBuilder wordRun = new StringBuilder();
        int len = nfkc.length();
        for (int i = 0; i < len; ) {
            int cp = nfkc.codePointAt(i);
            int step = Character.charCount(cp);
            if (isHan(cp)) {
                flushWordRun(wordRun, tokens);
                hanRun.appendCodePoint(cp);
            } else if (Character.isLetterOrDigit(cp)) {
                flushHanRun(hanRun, tokens);
                wordRun.appendCodePoint(cp);
            } else {
                flushHanRun(hanRun, tokens);
                flushWordRun(wordRun, tokens);
            }
            i += step;
        }
        flushHanRun(hanRun, tokens);
        flushWordRun(wordRun, tokens);
        return tokens;
    }

    /** 解析查询字符串为子句列表与去重后的全局查询 token（带上限防 DoS）。 */
    static QuerySpec parseQuery(String rawQuery) {
        String normalizedRaw = normalize(rawQuery);
        if (normalizedRaw.isEmpty()) {
            return new QuerySpec("", List.of(), List.of());
        }
        String nfkc = Normalizer.normalize(rawQuery, Normalizer.Form.NFKC).strip();
        String[] parts = nfkc.split("[\\s\\p{Z},，、;；|]+");

        ArrayList<RawClause> rawClauses = new ArrayList<>();
        LinkedHashSet<String> seenClauses = new LinkedHashSet<>();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            String clauseNorm = part.toLowerCase(Locale.ROOT);
            if (!seenClauses.add(clauseNorm)) {
                continue;
            }
            List<String> rawTokens = dedup(tokenizeText(part));
            if (rawTokens.isEmpty()) {
                continue;
            }
            rawClauses.add(new RawClause(clauseNorm, rawTokens));
            if (rawClauses.size() >= MAX_CLAUSES) {
                break;
            }
        }
        if (rawClauses.isEmpty()) {
            return new QuerySpec(normalizedRaw, List.of(), List.of());
        }

        // 仅在整体存在非虚词 token 时才剔除口语虚词，避免纯虚词查询被清空。
        boolean hasNonFiller = false;
        outer:
        for (RawClause clause : rawClauses) {
            for (String token : clause.tokens()) {
                if (!QUERY_FILLERS.contains(token)) {
                    hasNonFiller = true;
                    break outer;
                }
            }
        }

        ArrayList<QueryClause> clauses = new ArrayList<>(rawClauses.size());
        LinkedHashSet<String> allTokens = new LinkedHashSet<>();
        for (RawClause rawClause : rawClauses) {
            ArrayList<String> kept = new ArrayList<>(rawClause.tokens().size());
            for (String token : rawClause.tokens()) {
                if (hasNonFiller && QUERY_FILLERS.contains(token)) {
                    continue;
                }
                if (allTokens.size() >= MAX_QUERY_TOKENS && !allTokens.contains(token)) {
                    continue;
                }
                kept.add(token);
                allTokens.add(token);
            }
            if (!kept.isEmpty()) {
                clauses.add(new QueryClause(rawClause.normalized(), List.copyOf(kept)));
            }
        }
        return new QuerySpec(normalizedRaw, List.copyOf(clauses), List.copyOf(allTokens));
    }

    private record RawClause(String normalized, List<String> tokens) {
    }

    private static List<String> dedup(List<String> raw) {
        LinkedHashSet<String> set = new LinkedHashSet<>(raw);
        return List.copyOf(set);
    }

    private static void flushHanRun(StringBuilder run, List<String> out) {
        if (run.isEmpty()) {
            return;
        }
        int[] cps = run.codePoints().toArray();
        run.setLength(0);
        if (cps.length == 1) {
            out.add(new String(cps, 0, 1));
            return;
        }
        for (int i = 0; i < cps.length - 1; i++) {
            out.add(new String(cps, i, 2));
        }
    }

    /**
     * 按驼峰与大写缩写边界切分拉丁/数字串：
     * <ul>
     *   <li>{@code listLeaveRequests} → {@code list}, {@code leave}, {@code requests}</li>
     *   <li>{@code getHTTPUrl} → {@code get}, {@code http}, {@code url}</li>
     *   <li>{@code OAuthToken} → {@code oauth}, {@code token}（单字前缀大写不拆）</li>
     *   <li>{@code IDCard} → {@code id}, {@code card}</li>
     * </ul>
     */
    private static void flushWordRun(StringBuilder run, List<String> out) {
        if (run.isEmpty()) {
            return;
        }
        int[] cps = run.codePoints().toArray();
        run.setLength(0);
        int start = 0;
        int upperRun = Character.isUpperCase(cps[0]) ? 1 : 0;
        for (int i = 1; i < cps.length; i++) {
            int prev = cps[i - 1];
            int curr = cps[i];
            boolean prevLower = Character.isLowerCase(prev);
            boolean currUpper = Character.isUpperCase(curr);
            boolean nextLower = (i + 1 < cps.length) && Character.isLowerCase(cps[i + 1]);
            boolean split = (prevLower && currUpper)
                    || (upperRun >= 2 && currUpper && nextLower);
            if (split) {
                emitWord(cps, start, i, out);
                start = i;
                upperRun = currUpper ? 1 : 0;
            } else {
                upperRun = currUpper ? upperRun + 1 : 0;
            }
        }
        emitWord(cps, start, cps.length, out);
    }

    private static void emitWord(int[] cps, int start, int end, List<String> out) {
        if (end <= start) {
            return;
        }
        String word = new String(cps, start, end - start).toLowerCase(Locale.ROOT);
        if (!word.isEmpty()) {
            out.add(word);
        }
    }
}
