package com.paicli.memory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 长期记忆混合召回的端到端测试：真实 ES（隧道到 localhost:9200）+ 真实 Ollama Embedding。
 *
 * <p>默认跳过，{@code RAG_IT_ES=1} 时启用。索引维度从实际 Embedding 模型探测，
 * 不依赖 {@code ES_EMBEDDING_DIMS}，换模型不会误报维度不匹配。</p>
 */
@EnabledIfEnvironmentVariable(named = "RAG_IT_ES", matches = "true")
class MemorySemanticEndToEndTest {

    private static final String ES_URL = "http://localhost:9200";

    @TempDir
    Path tempDir;
    private LongTermMemory memory;
    private MemoryEmbedder embedder;
    private EsMemoryIndex index;
    private MemoryIndexSync sync;

    @BeforeEach
    void setUp() throws Exception {
        memory = new LongTermMemory(tempDir.toFile());
        embedder = MemoryIndexes.defaultEmbedder();
        int dims = embedder.embed("维度探测").length;
        assertTrue(dims > 0, "Embedding 模型必须返回非空向量");
        index = new EsMemoryIndex("paicli-memory-it-" + dims,
                ES_URL, null, null, null, dims, "it-" + UUID.randomUUID());
        sync = new MemoryIndexSync(memory, index, embedder);
    }

    @AfterEach
    void tearDown() throws Exception {
        index.delete(index.snapshot().stream().map(MemorySemanticIndex.Doc::key).toList());
        index.close();
    }

    @Test
    void reindexThenSemanticRecallFindsMemoryWithoutKeywordOverlap() throws Exception {
        memory.store(entry("f1", "偏好用 Spring Boot 写 Java 服务，数据库 PostgreSQL"));

        assertEquals(1, sync.syncNow().indexed());

        // 查询和记忆正文没有任何 jieba 词项重合：能召回只能来自语义腿
        List<MemoryEntry> results = new MemoryRetriever(memory, index, embedder)
                .retrieve("技术栈怎么选型", 3);

        assertFalse(results.isEmpty(), "语义腿应召回这条记忆");
        assertEquals("f1", results.get(0).getId());
    }

    @Test
    void keywordLegStillRanksExactKeyword() throws Exception {
        memory.store(entry("f1", "偏好用 Spring Boot 写 Java 服务，数据库 PostgreSQL"));
        memory.store(entry("f2", "项目部署在 Kubernetes 集群上，用 Helm 管理发布"));
        sync.syncNow();

        List<MemoryEntry> results = new MemoryRetriever(memory, index, embedder)
                .retrieve("Helm", 3);

        assertFalse(results.isEmpty());
        assertEquals("f2", results.get(0).getId());
    }

    @Test
    void secondSyncDoesNotReembedUnchangedEntries() throws Exception {
        memory.store(entry("f1", "偏好用 Spring Boot 写 Java 服务"));
        sync.syncNow();

        assertEquals(0, sync.syncNow().indexed());
    }

    @Test
    void unreachableEsFallsBackToKeywordLeg() throws Exception {
        memory.store(entry("f1", "项目用 Kubernetes 部署服务"));

        EsMemoryIndex down = new EsMemoryIndex("paicli-memory-it-down",
                "http://localhost:59999", null, null, null, 1024, "it-down");
        List<MemoryEntry> results = new MemoryRetriever(memory, down, embedder)
                .retrieve("Kubernetes", 3);

        assertFalse(results.isEmpty(), "ES 不可达时必须回退本地关键词召回");
        assertEquals("f1", results.get(0).getId());
    }

    private static MemoryEntry entry(String id, String content) {
        return new MemoryEntry(id, content, MemoryEntry.MemoryType.FACT, null, 10);
    }
}
