package com.paicli.memory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 语义腿 + 关键词腿混合召回的单元测试；索引和 Embedding 都用桩，不碰网络。
 */
class MemoryRetrieverSemanticTest {

    @TempDir
    Path tempDir;
    private LongTermMemory memory;

    @BeforeEach
    void setUp() {
        memory = new LongTermMemory(tempDir.toFile());
    }

    @Test
    void semanticLegRecallsMemoryWithoutKeywordOverlap() {
        memory.store(entry("f1", "用户偏好 Spring Boot"));

        StubIndex index = new StubIndex(Map.of("f1", 0.9));
        List<MemoryEntry> results = new MemoryRetriever(memory, index, new StubEmbedder())
                .retrieve("习惯用哪个框架", 5);

        assertEquals(1, results.size());
        assertEquals("f1", results.get(0).getId());
    }

    @Test
    void dualHitRanksAboveSingleLeg() {
        memory.store(entry("kw-only", "redis 缓存"));
        memory.store(entry("sem-only", "分布式键值存储"));
        memory.store(entry("both", "redis 集群"));

        StubIndex index = new StubIndex(Map.of("sem-only", 0.8, "both", 0.8));
        List<MemoryEntry> results = new MemoryRetriever(memory, index, new StubEmbedder())
                .retrieve("redis", 5);

        assertEquals("both", results.get(0).getId());
    }

    @Test
    void searchFailureFallsBackToKeywordLeg() {
        memory.store(entry("f1", "redis 缓存"));

        StubIndex index = new StubIndex(Map.of());
        index.failure = "boom";
        List<MemoryEntry> results = new MemoryRetriever(memory, index, new StubEmbedder())
                .retrieve("redis", 5);

        assertFalse(results.isEmpty());
        assertEquals("f1", results.get(0).getId());
        assertEquals(1, index.searches);
    }

    @Test
    void breakerStopsCallingIndexAfterThreeFailures() {
        memory.store(entry("f1", "redis 缓存"));

        StubIndex index = new StubIndex(Map.of());
        index.failure = "boom";
        MemoryRetriever retriever = new MemoryRetriever(memory, index, new StubEmbedder());

        for (int i = 0; i < 4; i++) {
            assertFalse(retriever.retrieve("redis", 5).isEmpty(), "关键词腿必须继续可用");
        }
        assertEquals(MemoryRetriever.MAX_CONSECUTIVE_FAILURES, index.searches,
                "熔断打开后不应继续调用索引");
    }

    @Test
    void embeddingFailureFallsBackWithoutCallingIndex() {
        memory.store(entry("f1", "redis 缓存"));

        StubIndex index = new StubIndex(Map.of());
        StubEmbedder embedder = new StubEmbedder();
        embedder.failure = "embedding service down";
        List<MemoryEntry> results = new MemoryRetriever(memory, index, embedder)
                .retrieve("redis", 5);

        assertFalse(results.isEmpty());
        assertEquals(0, index.searches);
    }

    @Test
    void semanticHitsForInvisibleEntriesAreIgnored() {
        memory.store(new MemoryEntry("other-project", "其他项目使用 Python",
                MemoryEntry.MemoryType.FACT, Map.of("scope", "project", "project", "/repo/other"), 10));

        StubIndex index = new StubIndex(Map.of("other-project", 0.9));
        List<MemoryEntry> results = new MemoryRetriever(memory, index, new StubEmbedder())
                .retrieveLongTerm("Python", 5, "/repo/current");

        assertTrue(results.isEmpty());
    }

    private static MemoryEntry entry(String id, String content) {
        return new MemoryEntry(id, content, MemoryEntry.MemoryType.FACT, null, 10);
    }

    static class StubIndex implements MemorySemanticIndex {
        private final Map<String, Double> scores;
        String failure;
        int searches;

        StubIndex(Map<String, Double> scores) {
            this.scores = scores;
        }

        @Override
        public List<Hit> search(float[] queryEmbedding, String projectKey, int topK) throws IOException {
            searches++;
            if (failure != null) {
                throw new IOException(failure);
            }
            List<Hit> hits = new ArrayList<>();
            scores.forEach((id, score) -> hits.add(new Hit(id, "", "global", score)));
            return hits;
        }

        @Override
        public List<Doc> snapshot() {
            return List.of();
        }

        @Override
        public void upsert(List<Upsert> upserts) {
        }

        @Override
        public void delete(List<String> docKeys) {
        }

        @Override
        public void close() {
        }
    }

    static class StubEmbedder implements MemoryEmbedder {
        String failure;
        int calls;

        @Override
        public float[] embed(String text) throws IOException {
            calls++;
            if (failure != null) {
                throw new IOException(failure);
            }
            return new float[]{1.0f, 0.0f};
        }

        @Override
        public String model() {
            return "stub:1";
        }
    }
}
