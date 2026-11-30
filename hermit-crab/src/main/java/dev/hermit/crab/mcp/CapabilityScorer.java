package dev.hermit.crab.mcp;

import java.util.List;

/**
 * 能力检索打分排序策略接口。
 * 默认实现为纯 Java 的 {@link Bm25fCapabilityScorer}；后续如需接入可选的本地/远端 Embedding
 * 做 Hybrid RRF 语义检索，可直接在此接口扩展而不改动目录协议层。
 */
interface CapabilityScorer {

    record Scored(SearchDocument document, double score, int fullClauses, int matchedTokens) {
    }

    List<Scored> score(SearchTokenizer.QuerySpec query, List<SearchDocument> candidates);
}
