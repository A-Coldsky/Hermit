package dev.hermit.crab.mcp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import dev.hermit.crab.mcp.SearchDocument.Field;
import dev.hermit.crab.mcp.SearchTokenizer.QueryClause;
import dev.hermit.crab.mcp.SearchTokenizer.QuerySpec;

/**
 * 纯 Java BM25F 分字段加权打分器。
 * <ul>
 *   <li>跨字段加权归一化词频 {@code tfWeighted} + Lucene 非负 IDF {@code ln(1 + (N - df + 0.5) / (df + 0.5))}。</li>
 *   <li>仅基于本次 API Key 可见候选集计算统计量，避免跨 Key 统计泄露。</li>
 *   <li>两级子句覆盖：存在全部查询子句完整命中的能力时优先只保留这些；否则退回 BM25F 词级排序，高 IDF 业务词自然居前。</li>
 *   <li>精确标识符（{@code conch__action} / {@code action} / 上游工具名）与连续短语子串叠加正向加分。</li>
 * </ul>
 */
final class Bm25fCapabilityScorer implements CapabilityScorer {
    private static final double K1 = 1.2;
    private static final double EXACT_IDENTIFIER_BONUS = 1000.0;
    private static final double CLAUSE_COMPLETE_FACTOR = 0.25;
    private static final double PHRASE_PRIMARY_FACTOR = 0.35;
    private static final double PHRASE_CAPABILITY_FACTOR = 0.20;
    private static final double PHRASE_CONCH_FACTOR = 0.10;

    @Override
    public List<Scored> score(QuerySpec query, List<SearchDocument> candidates) {
        if (query == null || query.isEmpty() || candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        int n = candidates.size();
        Field[] fields = Field.values();
        double[] avgdl = computeAvgFieldLengths(candidates, fields);
        Map<String, Double> idfMap = computeIdf(query.allTokens(), candidates, n);

        ArrayList<Scored> scored = new ArrayList<>();
        int totalClauses = query.clauses().size();
        boolean anyAllClausesMatched = false;

        for (SearchDocument doc : candidates) {
            boolean exactMatch = doc.matchesExactIdentifier(query.normalizedRaw());
            double bm25 = 0.0;
            int matchedTokens = 0;

            for (String token : query.allTokens()) {
                double tfWeighted = 0.0;
                for (Field field : fields) {
                    int tf = doc.tf(field, token);
                    if (tf <= 0) {
                        continue;
                    }
                    double dl = doc.fieldLength(field);
                    double avg = avgdl[field.ordinal()];
                    double norm = 1.0 - field.b() + field.b() * (dl / avg);
                    if (norm <= 0.0) {
                        norm = 1.0;
                    }
                    tfWeighted += field.weight() * (tf / norm);
                }
                if (tfWeighted > 0.0) {
                    matchedTokens++;
                    double idf = idfMap.getOrDefault(token, 0.0);
                    bm25 += idf * ((tfWeighted * (K1 + 1.0)) / (tfWeighted + K1));
                }
            }

            if (matchedTokens == 0 && !exactMatch) {
                continue;
            }

            int fullClauses = 0;
            double bonus = 0.0;
            for (QueryClause clause : query.clauses()) {
                double clauseIdfSum = 0.0;
                boolean allClauseTokens = !clause.tokens().isEmpty();
                for (String token : clause.tokens()) {
                    clauseIdfSum += idfMap.getOrDefault(token, 0.0);
                    if (allClauseTokens && !doc.hasTokenAnywhere(token)) {
                        allClauseTokens = false;
                    }
                }
                String phrase = clause.rawNormalized();
                boolean literalPrimary = doc.containsLiteralInPrimary(phrase);
                boolean literalCapability = literalPrimary || doc.containsLiteralInCapability(phrase);
                boolean literalConch = doc.containsLiteralInConch(phrase);

                if (allClauseTokens || literalCapability || literalConch) {
                    fullClauses++;
                    bonus += CLAUSE_COMPLETE_FACTOR * clauseIdfSum;
                }
                if (phrase.length() >= 2) {
                    if (literalPrimary) {
                        bonus += PHRASE_PRIMARY_FACTOR * clauseIdfSum;
                    } else if (literalCapability) {
                        bonus += PHRASE_CAPABILITY_FACTOR * clauseIdfSum;
                    } else if (literalConch) {
                        bonus += PHRASE_CONCH_FACTOR * clauseIdfSum;
                    }
                }
            }

            if (exactMatch) {
                fullClauses = totalClauses;
                bonus += EXACT_IDENTIFIER_BONUS;
            }
            if (fullClauses == totalClauses && totalClauses > 0) {
                anyAllClausesMatched = true;
            }
            scored.add(new Scored(doc, bm25 + bonus, fullClauses, matchedTokens));
        }

        if (scored.isEmpty()) {
            return List.of();
        }
        if (anyAllClausesMatched) {
            scored.removeIf(item -> item.fullClauses() < totalClauses);
        }
        // 稳定排序：按总分倒序；同分保留原候选顺序。
        scored.sort((a, b) -> Double.compare(b.score(), a.score()));
        return scored;
    }

    private static double[] computeAvgFieldLengths(List<SearchDocument> candidates, Field[] fields) {
        double[] sums = new double[fields.length];
        int[] nonEmptyCounts = new int[fields.length];
        for (SearchDocument doc : candidates) {
            for (Field field : fields) {
                int len = doc.fieldLength(field);
                if (len > 0) {
                    sums[field.ordinal()] += len;
                    nonEmptyCounts[field.ordinal()]++;
                }
            }
        }
        double[] avgdl = new double[fields.length];
        for (int i = 0; i < fields.length; i++) {
            avgdl[i] = nonEmptyCounts[i] > 0 ? sums[i] / nonEmptyCounts[i] : 1.0;
        }
        return avgdl;
    }

    private static Map<String, Double> computeIdf(List<String> tokens, List<SearchDocument> candidates, int n) {
        HashMap<String, Double> idf = new HashMap<>(tokens.size() * 2);
        for (String token : tokens) {
            int df = 0;
            for (SearchDocument doc : candidates) {
                if (doc.hasTokenAnywhere(token)) {
                    df++;
                }
            }
            double value = Math.log(1.0 + (n - df + 0.5) / (df + 0.5));
            idf.put(token, value);
        }
        return idf;
    }
}
