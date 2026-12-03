package dev.hermit.crab.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import dev.hermit.common.model.Action;
import dev.hermit.common.model.CapabilityGroups;
import dev.hermit.common.model.CapabilityKind;
import dev.hermit.common.model.ConchDoc;

/**
 * 能力检索协调器：负责有界文档词法缓存、结构化筛选、调用 {@link CapabilityScorer} 排序、
 * 20 条窗口截断、收窄分面（{@code narrowBy}）聚合以及空命中/截断提示生成。
 */
final class CapabilitySearch {
    static final int RESULT_LIMIT = 20;
    static final int MAX_FACET_BUCKETS = 8;
    private static final int MAX_CACHED_CONCHES = 128;

    static final String READ_ONLY_KIND_HINT = "这把 API Key 只允许查看和调用只读能力（kind=read）。";

    private final CapabilityScorer scorer;
    private final Object cacheLock = new Object();
    /**
     * 按对象身份做键：ConchDoc 是 record，equals/hashCode 会遍历整个规则包，
     * 每个能力查一次缓存就要把整个包算一遍哈希，能力多的包搜索会明显变慢。
     */
    private final LinkedHashMap<ConchIdentity, Map<String, SearchDocument>> docCache =
            new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<ConchIdentity, Map<String, SearchDocument>> eldest) {
                    return size() > MAX_CACHED_CONCHES;
                }
            };

    private record ConchIdentity(ConchDoc doc) {
        @Override
        public boolean equals(Object other) {
            return other instanceof ConchIdentity that && that.doc == doc;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(doc);
        }
    }

    int cachedConches() {
        synchronized (cacheLock) {
            return docCache.size();
        }
    }

    CapabilitySearch() {
        this(new Bm25fCapabilityScorer());
    }

    CapabilitySearch(CapabilityScorer scorer) {
        this.scorer = scorer;
    }

    /** 取出或构建某不可变 ConchDoc 下的能力词法文档；规则包热更新换了新 ConchDoc 自动失效。 */
    SearchDocument documentFor(ConchDoc conch, Action action) {
        ConchIdentity key = new ConchIdentity(conch);
        Map<String, SearchDocument> byAction;
        synchronized (cacheLock) {
            byAction = docCache.get(key);
        }
        if (byAction == null) {
            Map<String, SearchDocument> built = buildConchDocuments(conch);
            synchronized (cacheLock) {
                docCache.put(key, built);
            }
            byAction = built;
        }
        SearchDocument cached = byAction.get(action.name());
        return cached != null ? cached : SearchDocument.ofCapability(conch, action);
    }

    Map<String, Object> search(
            List<SearchDocument> visibleDocs,
            String query,
            String conch,
            String group,
            boolean ungrouped,
            CapabilityKind kindFilter,
            boolean readOnlyKey
    ) {
        SearchTokenizer.QuerySpec querySpec = SearchTokenizer.parseQuery(query);
        String conchFilter = conch == null ? "" : conch.strip();
        String groupFilter = group == null ? "" : group.strip();
        boolean hasQuery = !querySpec.isEmpty();
        boolean hasRawQuery = query != null && !query.isBlank();
        boolean hasConch = !conchFilter.isEmpty();
        boolean hasGroup = !groupFilter.isEmpty();
        boolean hasKind = kindFilter != null;

        boolean conchVisible = false;
        boolean groupMatchedAnyVisible = false;
        LinkedHashSet<String> availableGroups = new LinkedHashSet<>();
        LinkedHashSet<String> visibleConches = new LinkedHashSet<>();
        ArrayList<SearchDocument> filtered = new ArrayList<>();

        if (hasQuery || hasRawQuery || hasConch || hasGroup || ungrouped || hasKind) {
            for (SearchDocument doc : visibleDocs) {
                visibleConches.add(doc.conch());
                if (hasConch && !doc.conch().equals(conchFilter)) {
                    continue;
                }
                conchVisible = true;
                if (doc.group() != null) {
                    if (availableGroups.size() <= MAX_FACET_BUCKETS) {
                        availableGroups.add(doc.group());
                    }
                    if (hasGroup && CapabilityGroups.matches(doc.group(), groupFilter)) {
                        groupMatchedAnyVisible = true;
                    }
                }
                if (ungrouped && doc.group() != null) {
                    continue;
                }
                if (hasGroup && !CapabilityGroups.matches(doc.group(), groupFilter)) {
                    continue;
                }
                if (hasKind && doc.kind() != kindFilter) {
                    continue;
                }
                filtered.add(doc);
            }
        }

        List<SearchDocument> ranked;
        if (hasRawQuery) {
            if (!hasQuery) {
                // 仅有标点/无法切出有效词时返回 0 命中。
                ranked = List.of();
            } else {
                List<CapabilityScorer.Scored> scored = scorer.score(querySpec, filtered);
                ArrayList<SearchDocument> ordered = new ArrayList<>(scored.size());
                for (CapabilityScorer.Scored item : scored) {
                    ordered.add(item.document());
                }
                ranked = ordered;
            }
        } else {
            ranked = filtered;
        }

        int total = ranked.size();
        int shown = Math.min(RESULT_LIMIT, total);
        ArrayList<Map<String, Object>> matches = new ArrayList<>(shown);
        for (int i = 0; i < shown; i++) {
            matches.add(ranked.get(i).toMatchRow());
        }

        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        result.put("matches", matches);
        result.put("total", total);

        if (total == 0) {
            result.put("hint", emptyHint(
                    hasConch, conchVisible, hasGroup, groupFilter, groupMatchedAnyVisible,
                    hasKind, kindFilter, readOnlyKey, availableGroups, visibleConches));
        } else if (total > RESULT_LIMIT) {
            result.put("truncated", true);
            Map<String, Object> narrowBy = buildNarrowBy(ranked, hasConch, hasGroup, groupFilter, ungrouped, hasKind);
            if (!narrowBy.isEmpty()) {
                result.put("narrowBy", narrowBy);
                result.put("hint", "共命中 " + total + " 个能力，当前仅展示前 " + RESULT_LIMIT
                        + " 条。可结合 narrowBy 传 conch、group、kind 或补充更具体的关键词收窄范围。");
            } else {
                result.put("hint", "共命中 " + total + " 个能力，当前仅展示前 " + RESULT_LIMIT
                        + " 条。可补充更具体的关键词收窄范围。");
            }
        }
        return result;
    }

    private static String emptyHint(
            boolean hasConch,
            boolean conchVisible,
            boolean hasGroup,
            String groupFilter,
            boolean groupMatchedAnyVisible,
            boolean hasKind,
            CapabilityKind kindFilter,
            boolean readOnlyKey,
            LinkedHashSet<String> availableGroups,
            LinkedHashSet<String> visibleConches
    ) {
        if (hasConch && !conchVisible) {
            return McpCatalog.SEARCH_NO_CONCH;
        }
        if (readOnlyKey && hasKind && kindFilter != CapabilityKind.READ) {
            return READ_ONLY_KIND_HINT;
        }
        if (hasGroup && !groupMatchedAnyVisible) {
            String prefixCorrection = groupPrefixCorrection(groupFilter, visibleConches);
            if (!availableGroups.isEmpty()) {
                ArrayList<String> shown = new ArrayList<>(MAX_FACET_BUCKETS);
                for (String g : availableGroups) {
                    if (shown.size() < MAX_FACET_BUCKETS) {
                        shown.add(g);
                    }
                }
                boolean more = availableGroups.size() > MAX_FACET_BUCKETS;
                return "没有这个分组，或当前 Key 看不到该分组下的能力。"
                        + prefixCorrection
                        + "当前可见分组：" + String.join("、", shown)
                        + (more ? " 等" : "") + "。";
            }
            if (hasConch) {
                return "该系统没有声明分组，可省略 group 或传 ungrouped: true 浏览。";
            }
            if (!prefixCorrection.isEmpty()) {
                return "没有这个分组。" + prefixCorrection;
            }
        }
        return McpCatalog.SEARCH_EMPTY;
    }

    /** 检测常见误用：把规则包名拼在 group 前面（如 bos_mail/send 或 bos_mail:send）。 */
    private static String groupPrefixCorrection(String groupFilter, LinkedHashSet<String> visibleConches) {
        if (groupFilter == null || groupFilter.isBlank() || visibleConches == null || visibleConches.isEmpty()) {
            return "";
        }
        int slash = groupFilter.indexOf('/');
        int colon = groupFilter.indexOf(':');
        int sep = slash >= 0 && colon >= 0 ? Math.min(slash, colon) : Math.max(slash, colon);
        if (sep <= 0 || sep >= groupFilter.length() - 1) {
            return "";
        }
        String prefix = groupFilter.substring(0, sep);
        String rest = groupFilter.substring(sep + 1);
        if (visibleConches.contains(prefix)) {
            return "group 只填分组路径本身，不要带规则包名前缀（请改传 conch=\"" + prefix + "\"、group=\"" + rest + "\"）。";
        }
        return "";
    }

    private static Map<String, Object> buildNarrowBy(
            List<SearchDocument> hits,
            boolean hasConch,
            boolean hasGroup,
            String groupFilter,
            boolean ungrouped,
            boolean hasKind
    ) {
        LinkedHashMap<String, Object> narrow = new LinkedHashMap<>();

        // 1) 按系统分面（未指定 conch 且跨越 ≥ 2 个系统时）
        if (!hasConch) {
            LinkedHashMap<String, CountBucket> byConch = new LinkedHashMap<>();
            for (SearchDocument doc : hits) {
                byConch.computeIfAbsent(doc.conch(), k -> new CountBucket(doc.conch(), null, doc.conchTitle()))
                        .count++;
            }
            if (byConch.size() >= 2) {
                List<Map<String, Object>> rows = topBuckets(byConch).stream()
                        .map(b -> {
                            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                            row.put("conch", b.conch);
                            row.put("title", b.title);
                            row.put("count", b.count);
                            return (Map<String, Object>) row;
                        })
                        .toList();
                narrow.put("conches", rows);
            }
        }

        // 2) 按分组分面 + 未分组计数
        int ungroupedCount = 0;
        for (SearchDocument doc : hits) {
            if (doc.group() == null) {
                ungroupedCount++;
            }
        }
        if (!ungrouped) {
            LinkedHashMap<String, CountBucket> exactGroups = new LinkedHashMap<>();
            for (SearchDocument doc : hits) {
                if (doc.group() == null) {
                    continue;
                }
                if (hasGroup && doc.group().equals(groupFilter)) {
                    // 已经精确停在当前组时，不把当前组本身当作下钻选项。
                    continue;
                }
                String key = doc.conch() + ":" + doc.group();
                exactGroups.computeIfAbsent(key, k -> new CountBucket(doc.conch(), doc.group(), doc.groupTitle()))
                        .count++;
            }
            LinkedHashMap<String, CountBucket> chosenGroups = exactGroups;
            // 未指定 group 且叶子分组过多时，上卷到一级分组以便一屏覆盖全貌。
            if (!hasGroup && exactGroups.size() > MAX_FACET_BUCKETS) {
                LinkedHashMap<String, CountBucket> parentGroups = new LinkedHashMap<>();
                for (SearchDocument doc : hits) {
                    if (doc.parentGroup() == null) {
                        continue;
                    }
                    String key = doc.conch() + ":" + doc.parentGroup();
                    parentGroups.computeIfAbsent(
                                    key, k -> new CountBucket(doc.conch(), doc.parentGroup(), doc.parentGroupTitle()))
                            .count++;
                }
                chosenGroups = parentGroups;
            }
            boolean narrows = chosenGroups.size() >= 2
                    || (chosenGroups.size() == 1
                    && chosenGroups.values().iterator().next().count < hits.size());
            if (narrows) {
                List<Map<String, Object>> rows = topBuckets(chosenGroups).stream()
                        .map(b -> {
                            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                            row.put("conch", b.conch);
                            row.put("group", b.group);
                            row.put("title", b.title);
                            row.put("count", b.count);
                            return (Map<String, Object>) row;
                        })
                        .toList();
                narrow.put("groups", rows);
            }
            if (!hasGroup && ungroupedCount > 0 && ungroupedCount < hits.size()) {
                narrow.put("ungroupedCount", ungroupedCount);
            }
        }

        // 3) 按风险类别分面（未指定 kind 且跨越 ≥ 2 种类别时）
        if (!hasKind) {
            int read = 0;
            int write = 0;
            int sensitive = 0;
            for (SearchDocument doc : hits) {
                switch (doc.kind()) {
                    case READ -> read++;
                    case WRITE -> write++;
                    case SENSITIVE -> sensitive++;
                }
            }
            int distinctKinds = (read > 0 ? 1 : 0) + (write > 0 ? 1 : 0) + (sensitive > 0 ? 1 : 0);
            if (distinctKinds >= 2) {
                LinkedHashMap<String, Object> kinds = new LinkedHashMap<>();
                if (read > 0) {
                    kinds.put(CapabilityKind.READ.wire(), read);
                }
                if (write > 0) {
                    kinds.put(CapabilityKind.WRITE.wire(), write);
                }
                if (sensitive > 0) {
                    kinds.put(CapabilityKind.SENSITIVE.wire(), sensitive);
                }
                narrow.put("kinds", kinds);
            }
        }

        return narrow;
    }

    private static List<CountBucket> topBuckets(LinkedHashMap<String, CountBucket> map) {
        ArrayList<CountBucket> list = new ArrayList<>(map.values());
        list.sort((a, b) -> Integer.compare(b.count, a.count));
        return list.size() <= MAX_FACET_BUCKETS ? list : list.subList(0, MAX_FACET_BUCKETS);
    }

    private static Map<String, SearchDocument> buildConchDocuments(ConchDoc conch) {
        LinkedHashMap<String, SearchDocument> map = new LinkedHashMap<>(conch.actions().size() * 2);
        for (Action action : conch.actions().values()) {
            map.put(action.name(), SearchDocument.ofCapability(conch, action));
        }
        return Map.copyOf(map);
    }

    private static final class CountBucket {
        final String conch;
        final String group;
        final String title;
        int count;

        CountBucket(String conch, String group, String title) {
            this.conch = conch;
            this.group = group;
            this.title = title;
        }
    }
}
