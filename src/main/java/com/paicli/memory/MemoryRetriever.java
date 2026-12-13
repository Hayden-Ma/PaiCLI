package com.paicli.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 记忆检索器 - 根据查询从长期记忆中检索最相关的信息。
 *
 * <p>召回是混合的，融合在 Java 里做，两条腿量纲统一到 {@code [0.3, 0.8]} 伪相似度：</p>
 * <ol>
 *   <li>关键词腿（本地）：查询用 jieba 分词，对记忆正文按子串出现次数算 BM25
 *       （k1=1.5, b=0.75，IDF 用 Lucene 变体）。文档侧不分词，规避中文分词歧义漏召回。</li>
 *   <li>语义腿（可选 ES kNN）：查询向量化后走 ES8 HNSW cosine 检索。索引不可用、
 *       向量化失败或连续失败触发熔断时自动跳过，只走关键词腿，用户无感。</li>
 *   <li>融合：取两条腿的较高分，双路都命中的加一次 0.1 加成。</li>
 *   <li>记忆正文完整包含查询原文时乘 1.25；再按写入时间衰减（24 小时内 1.0 → 0.5）。</li>
 * </ol>
 *
 * <p>索引只负责排序；正文、可见性和核实状态一律来自本地 JSON，ES 挂了不会影响内容正确性。</p>
 *
 * <p>注入 system prompt 时每条记忆都带写入时间和最后核实时间；超过
 * {@code paicli.memory.stale.days}（默认 30 天）未核实的条目会标注“可能已过时”。</p>
 */
public class MemoryRetriever {
    private static final Logger log = LoggerFactory.getLogger(MemoryRetriever.class);
    static final String STALE_DAYS_PROPERTY = "paicli.memory.stale.days";
    static final String STALE_DAYS_ENV = "PAICLI_MEMORY_STALE_DAYS";
    static final int DEFAULT_STALE_DAYS = 30;
    static final String STALE_LABEL = "可能已过时";
    static final double K1 = 1.5;
    static final double B = 0.75;
    static final double EXACT_MATCH_BOOST = 1.25;
    /** 单条腿的分数归一化区间，和代码检索的关键词腿契约一致。 */
    static final double LEG_SCORE_MIN = 0.3;
    static final double LEG_SCORE_MAX = 0.8;
    /** 两条腿都命中时的加成，只加一次。 */
    static final double DUAL_HIT_BONUS = 0.1;
    static final int MAX_CONSECUTIVE_FAILURES = 3;
    static final long BREAKER_MILLIS = 60_000;
    private static final int EMBEDDING_CACHE_SIZE = 16;

    private final LongTermMemory longTermMemory;
    private final Duration staleAfter;
    private final Clock clock;
    private final MemorySemanticIndex semanticIndex;
    private final MemoryEmbedder embedder;
    private final Map<String, float[]> queryEmbeddingCache = new LinkedHashMap<>(EMBEDDING_CACHE_SIZE,
            0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
            return size() > EMBEDDING_CACHE_SIZE;
        }
    };

    private int consecutiveFailures;
    private long breakerUntilMillis;
    private boolean breakerWarned;

    public MemoryRetriever(LongTermMemory longTermMemory) {
        this(longTermMemory, configuredStaleAfter(), Clock.systemDefaultZone(), null, null);
    }

    /**
     * @param staleAfter 超过多久未核实视为可能过时；null 或非正数表示不标注
     */
    MemoryRetriever(LongTermMemory longTermMemory, Duration staleAfter, Clock clock) {
        this(longTermMemory, staleAfter, clock, null, null);
    }

    public MemoryRetriever(LongTermMemory longTermMemory, MemorySemanticIndex semanticIndex,
                           MemoryEmbedder embedder) {
        this(longTermMemory, configuredStaleAfter(), Clock.systemDefaultZone(), semanticIndex, embedder);
    }

    MemoryRetriever(LongTermMemory longTermMemory, Duration staleAfter, Clock clock,
                    MemorySemanticIndex semanticIndex, MemoryEmbedder embedder) {
        this.longTermMemory = longTermMemory;
        this.staleAfter = staleAfter;
        this.clock = clock;
        this.semanticIndex = semanticIndex;
        this.embedder = embedder;
    }

    /**
     * 检索与查询最相关的记忆
     *
     * @param query 查询文本
     * @param limit 返回条数上限
     * @return 按相关度排序的记忆列表
     */
    public List<MemoryEntry> retrieve(String query, int limit) {
        return retrieveLongTerm(query, limit);
    }

    /**
     * 仅从长期记忆中检索稳定事实，用于 system prompt 注入。
     *
     * 当前轮用户输入和短期对话已经在 message history 里，不应再次以"相关记忆"身份
     * 注入给模型，否则容易让模型把当前请求误读成历史事实。
     */
    public List<MemoryEntry> retrieveLongTerm(String query, int limit) {
        return retrieveLongTerm(query, limit, null);
    }

    public List<MemoryEntry> retrieveLongTerm(String query, int limit, String projectKey) {
        List<MemoryEntry> entries = longTermMemory.getAll().stream()
                .filter(entry -> LongTermMemory.isVisibleInProject(entry, projectKey))
                .collect(Collectors.toList());
        if (entries.isEmpty()) return List.of();

        String queryLower = query == null ? "" : query.toLowerCase(Locale.ROOT).trim();
        Set<String> queryTerms = MemoryQueryTokenizer.tokenize(queryLower);
        if (queryTerms.isEmpty()) {
            if (queryLower.isEmpty()) return List.of();
            // 分词后为空的单字/特殊查询回退为整体子串匹配
            queryTerms = Set.of(queryLower);
        }

        Map<String, MemoryEntry> byId = new LinkedHashMap<>();
        for (MemoryEntry entry : entries) {
            byId.put(entry.getId(), entry);
        }

        Map<String, Double> keywordScores = normalize(keywordScores(entries, queryTerms));
        Map<String, Double> semanticScores = semanticScores(queryLower, byId, projectKey, limit);
        Map<String, Double> fused = fuse(keywordScores, semanticScores);

        List<ScoredEntry> scored = new ArrayList<>(fused.size());
        for (Map.Entry<String, Double> candidate : fused.entrySet()) {
            MemoryEntry entry = byId.get(candidate.getKey());
            if (entry == null) continue;
            double score = candidate.getValue();
            if (entry.getContent().toLowerCase(Locale.ROOT).contains(queryLower)) {
                score *= EXACT_MATCH_BOOST;
            }
            scored.add(new ScoredEntry(entry, score * timeDecay(entry)));
        }

        return scored.stream()
                .sorted(Comparator.comparingDouble(ScoredEntry::score).reversed())
                .limit(limit)
                .map(ScoredEntry::entry)
                .collect(Collectors.toList());
    }

    /**
     * 构建上下文：将相关记忆组装成文本，用于注入到 LLM 的 system prompt 中
     */
    public String buildContextForQuery(String query, int maxTokens) {
        return buildContextForQuery(query, maxTokens, null);
    }

    public String buildContextForQuery(String query, int maxTokens, String projectKey) {
        List<MemoryEntry> relevant = retrieveLongTerm(query, 10, projectKey);
        if (relevant.isEmpty()) return "";

        StringBuilder context = new StringBuilder();
        context.append("## 相关长期记忆\n\n");
        context.append("以下记忆是线索而不是事实；涉及版本、配置、路径等可能变化的信息，行动前先对照当前文件核实。\n\n");

        int usedTokens = 0;
        for (MemoryEntry entry : relevant) {
            if (usedTokens + entry.getTokenCount() > maxTokens) break;

            context.append(formatEntry(entry)).append("\n");
            usedTokens += entry.getTokenCount();
        }

        context.append("\n");
        return context.toString();
    }

    public boolean isStale(MemoryEntry entry) {
        if (staleAfter == null || staleAfter.isZero() || staleAfter.isNegative()) {
            return false;
        }
        return entry.getLastVerifiedAt().plus(staleAfter).isBefore(clock.instant());
    }

    private String formatEntry(MemoryEntry entry) {
        StringBuilder line = new StringBuilder("- [").append(entry.getType()).append("]");
        if ("true".equals(entry.getMetadata().get("verification_pending"))) {
            line.append("[自动提取，待核实]");
        }
        boolean stale = isStale(entry);
        if (stale) {
            line.append("[").append(STALE_LABEL).append("]");
        }
        boolean pending = "true".equals(entry.getMetadata().get("verification_pending"));
        line.append(" ").append(entry.getContent())
                .append("（写入 ").append(date(entry.getTimestamp()));
        if (pending) {
            line.append("，尚未经用户核实");
        } else {
            line.append("，最后核实 ").append(date(entry.getLastVerifiedAt()));
        }
        if (stale) {
            line.append("，已超过 ").append(staleAfter.toDays()).append(" 天未核实，使用前必须先核实");
        }
        return line.append("）").toString();
    }

    private LocalDate date(Instant instant) {
        return LocalDate.ofInstant(instant, clock.getZone());
    }

    private static Duration configuredStaleAfter() {
        String raw = System.getProperty(STALE_DAYS_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(STALE_DAYS_ENV);
        }
        if (raw == null || raw.isBlank()) {
            return Duration.ofDays(DEFAULT_STALE_DAYS);
        }
        try {
            return Duration.ofDays(Long.parseLong(raw.trim()));
        } catch (NumberFormatException e) {
            return Duration.ofDays(DEFAULT_STALE_DAYS);
        }
    }

    // ---------- 关键词腿（本地 jieba + BM25） ----------

    private Map<String, Double> keywordScores(List<MemoryEntry> entries, Set<String> queryTerms) {
        int docCount = entries.size();
        Map<String, Integer> docFreq = new HashMap<>();
        List<Map<String, Integer>> termFrequencies = new ArrayList<>(docCount);
        List<String> loweredContents = new ArrayList<>(docCount);
        long totalLength = 0;

        for (MemoryEntry entry : entries) {
            String contentLower = entry.getContent().toLowerCase(Locale.ROOT);
            Map<String, Integer> tf = new HashMap<>();
            for (String term : queryTerms) {
                int count = countOccurrences(contentLower, term);
                if (count > 0) {
                    tf.put(term, count);
                    docFreq.merge(term, 1, Integer::sum);
                }
            }
            termFrequencies.add(tf);
            loweredContents.add(contentLower);
            totalLength += Math.max(1, contentLower.length());
        }
        double avgDocLength = (double) totalLength / docCount;

        Map<String, Double> scores = new LinkedHashMap<>();
        for (int i = 0; i < docCount; i++) {
            double score = bm25(termFrequencies.get(i), docFreq, docCount,
                    avgDocLength, Math.max(1, loweredContents.get(i).length()));
            if (score > 0) {
                scores.put(entries.get(i).getId(), score);
            }
        }
        return scores;
    }

    // ---------- 语义腿（ES kNN） ----------

    private Map<String, Double> semanticScores(String queryLower, Map<String, MemoryEntry> byId,
                                               String projectKey, int limit) {
        if (semanticIndex == null || embedder == null || byId.isEmpty()) {
            return Map.of();
        }
        if (System.currentTimeMillis() < breakerUntilMillis) {
            return Map.of();
        }
        try {
            float[] queryVector = queryEmbedding(queryLower);
            List<MemorySemanticIndex.Hit> hits =
                    semanticIndex.search(queryVector, projectKey, Math.max(limit * 2, 20));
            Map<String, Double> rawScores = new LinkedHashMap<>();
            for (MemorySemanticIndex.Hit hit : hits) {
                if (!byId.containsKey(hit.entryId())) continue;
                rawScores.merge(hit.entryId(), Math.max(0.0, hit.similarity()), Math::max);
            }
            consecutiveFailures = 0;
            breakerWarned = false;
            return normalize(rawScores);
        } catch (Exception e) {
            registerSemanticFailure(e);
            return Map.of();
        }
    }

    private float[] queryEmbedding(String query) throws IOException {
        synchronized (queryEmbeddingCache) {
            float[] cached = queryEmbeddingCache.get(query);
            if (cached != null) {
                return cached;
            }
        }
        float[] vector = embedder.embed(query);
        synchronized (queryEmbeddingCache) {
            queryEmbeddingCache.put(query, vector);
        }
        return vector;
    }

    private void registerSemanticFailure(Exception e) {
        consecutiveFailures++;
        if (consecutiveFailures < MAX_CONSECUTIVE_FAILURES) {
            log.debug("语义记忆召回失败，本轮回退本地关键词: {}", e.getMessage());
            return;
        }
        consecutiveFailures = 0;
        breakerUntilMillis = System.currentTimeMillis() + BREAKER_MILLIS;
        if (!breakerWarned) {
            breakerWarned = true;
            log.warn("语义记忆召回连续失败，{} 秒内回退本地关键词: {}",
                    BREAKER_MILLIS / 1000, e.getMessage());
        }
    }

    // ---------- 融合与打分 ----------

    /** 把单条腿的原始分数 min-max 归一化到 [0.3, 0.8]；只有一个结果时给 0.55。 */
    private static Map<String, Double> normalize(Map<String, Double> rawScores) {
        if (rawScores.isEmpty()) {
            return rawScores;
        }
        double min = rawScores.values().stream().mapToDouble(Double::doubleValue).min().orElse(0);
        double max = rawScores.values().stream().mapToDouble(Double::doubleValue).max().orElse(0);
        Map<String, Double> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, Double> entry : rawScores.entrySet()) {
            double pseudo = max - min < 1e-9
                    ? 0.55
                    : LEG_SCORE_MIN + (LEG_SCORE_MAX - LEG_SCORE_MIN) * (entry.getValue() - min) / (max - min);
            normalized.put(entry.getKey(), pseudo);
        }
        return normalized;
    }

    /** 双路取较高分，双路都命中时加一次固定加成（和 CodeRetriever 的融合语义一致）。 */
    private static Map<String, Double> fuse(Map<String, Double> keywordScores,
                                             Map<String, Double> semanticScores) {
        Map<String, Double> fused = new LinkedHashMap<>(keywordScores);
        for (Map.Entry<String, Double> semantic : semanticScores.entrySet()) {
            Double keyword = fused.get(semantic.getKey());
            fused.put(semantic.getKey(), keyword == null
                    ? semantic.getValue()
                    : Math.max(keyword, semantic.getValue()) + DUAL_HIT_BONUS);
        }
        return fused;
    }

    /**
     * 标准 BM25：sum over query terms of idf * tf*(k1+1) / (tf + k1*(1-b+b*dl/avgdl))
     */
    private double bm25(Map<String, Integer> tf, Map<String, Integer> docFreq, int docCount,
                        double avgDocLength, int docLength) {
        double score = 0;
        for (Map.Entry<String, Integer> termTf : tf.entrySet()) {
            int df = docFreq.getOrDefault(termTf.getKey(), 1);
            double idf = Math.log(1 + (docCount - df + 0.5) / (df + 0.5));
            int freq = termTf.getValue();
            double lengthNorm = 1 - B + B * docLength / avgDocLength;
            score += idf * freq * (K1 + 1) / (freq + K1 * lengthNorm);
        }
        return score;
    }

    private static double timeDecay(MemoryEntry entry) {
        long ageMs = System.currentTimeMillis() - entry.getTimestamp().toEpochMilli();
        double ageHours = ageMs / (1000.0 * 60 * 60);
        return Math.max(0.5, 1.0 - ageHours / 24.0); // 24小时内从1.0衰减到0.5
    }

    private static int countOccurrences(String content, String term) {
        int count = 0;
        int index = 0;
        while ((index = content.indexOf(term, index)) >= 0) {
            count++;
            index += term.length();
        }
        return count;
    }

    private record ScoredEntry(MemoryEntry entry, double score) {}
}