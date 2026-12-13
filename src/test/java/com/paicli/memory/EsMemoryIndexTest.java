package com.paicli.memory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ES 语义记忆索引集成测试：需要本机可访问的 ES（隧道到 localhost:9200）。
 * 默认跳过，RAG_IT_ES=1 时启用；用 2 维向量桩，不调用真实 Embedding。
 */
@EnabledIfEnvironmentVariable(named = "RAG_IT_ES", matches = "true")
class EsMemoryIndexTest {

    private static final String ES_URL = "http://localhost:9200";
    // 每次用独立来源，避免和真实记忆索引的文档互相影响
    private final EsMemoryIndex index = new EsMemoryIndex(
            "paicli-memory-it-2", ES_URL, null, null, null, 2, "it-" + UUID.randomUUID());

    @AfterEach
    void tearDown() throws Exception {
        index.delete(index.snapshot().stream().map(MemorySemanticIndex.Doc::key).toList());
        index.close();
    }

    @Test
    void upsertSearchSnapshotAndDelete() throws Exception {
        index.upsert(List.of(
                new MemorySemanticIndex.Upsert(
                        new MemorySemanticIndex.Doc("m1", "", "global", "h1", "stub:1"),
                        new float[]{1.0f, 0.0f}),
                new MemorySemanticIndex.Upsert(
                        new MemorySemanticIndex.Doc("m2", "/repo/a", "project", "h2", "stub:1"),
                        new float[]{0.0f, 1.0f})));
        assertEquals(2, index.snapshot().size());

        List<MemorySemanticIndex.Hit> hits = index.search(new float[]{1.0f, 0.0f}, "/repo/a", 5);
        assertTrue(hits.stream().anyMatch(hit -> "m1".equals(hit.entryId())),
                "同向向量应召回全局条目");

        index.delete(List.of(MemorySemanticIndex.docKey("", "global", "m1"),
                MemorySemanticIndex.docKey("/repo/a", "project", "m2")));
        assertEquals(0, index.snapshot().size());
    }

    @Test
    void projectEntriesAreVisibleOnlyInsideTheirProject() throws Exception {
        index.upsert(List.of(
                new MemorySemanticIndex.Upsert(
                        new MemorySemanticIndex.Doc("global", "", "global", "hg", "stub:1"),
                        new float[]{1.0f, 0.0f}),
                new MemorySemanticIndex.Upsert(
                        new MemorySemanticIndex.Doc("a-only", "/repo/a", "project", "ha", "stub:1"),
                        new float[]{1.0f, 0.0f})));

        assertTrue(index.search(new float[]{1.0f, 0.0f}, "/repo/a", 5).stream()
                .anyMatch(hit -> "a-only".equals(hit.entryId())));
        assertTrue(index.search(new float[]{1.0f, 0.0f}, "/repo/b", 5).stream()
                .noneMatch(hit -> "a-only".equals(hit.entryId())));
    }
}
