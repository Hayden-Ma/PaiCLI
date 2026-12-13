package com.paicli.memory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * 差量同步：本地 JSON 是事实来源，索引只做对齐；用假索引和假 Embedding，完全离线。
 */
class MemoryIndexSyncTest {

    @TempDir
    Path tempDir;
    private LongTermMemory memory;
    private FakeIndex index;
    private FakeEmbedder embedder;
    private MemoryIndexSync sync;

    @BeforeEach
    void setUp() {
        memory = new LongTermMemory(tempDir.toFile());
        index = new FakeIndex();
        embedder = new FakeEmbedder();
        sync = new MemoryIndexSync(memory, index, embedder);
    }

    @Test
    void initialSyncIndexesAllEntries() throws Exception {
        memory.store(entry("f1", "用户偏好中文回答"));
        memory.store(entry("f2", "项目使用 Java 17"));

        MemoryIndexSync.SyncResult result = sync.syncNow();

        assertEquals(2, result.indexed());
        assertEquals(2, result.total());
        assertEquals(2, index.docs.size());
        assertEquals(2, embedder.embedded);
    }

    @Test
    void unchangedEntriesAreNotReembedded() throws Exception {
        memory.store(entry("f1", "用户偏好中文回答"));
        sync.syncNow();

        MemoryIndexSync.SyncResult result = sync.syncNow();

        assertEquals(0, result.indexed());
        assertEquals(1, embedder.embedded);
    }

    @Test
    void changedContentReembedsOnlyThatEntry() throws Exception {
        memory.store(entry("f1", "项目使用 Java 17"));
        memory.store(entry("f2", "用户偏好中文回答"));
        sync.syncNow();

        memory.delete("f1");
        memory.store(entry("f1", "项目使用 Java 21"));
        MemoryIndexSync.SyncResult result = sync.syncNow();

        assertEquals(1, result.indexed());
        assertEquals(3, embedder.embedded);
        assertEquals(2, index.docs.size());
    }

    @Test
    void deletedEntriesAreRemovedFromIndex() throws Exception {
        memory.store(entry("f1", "项目使用 Java 17"));
        memory.store(entry("f2", "用户偏好中文回答"));
        sync.syncNow();

        memory.delete("f1");
        MemoryIndexSync.SyncResult result = sync.syncNow();

        assertEquals(1, result.deleted());
        assertEquals(1, index.docs.size());
    }

    @Test
    void embeddingModelChangeRebuildsEverything() throws Exception {
        memory.store(entry("f1", "项目使用 Java 17"));
        memory.store(entry("f2", "用户偏好中文回答"));
        sync.syncNow();

        embedder.model = "stub:2";
        MemoryIndexSync.SyncResult result = sync.syncNow();

        assertEquals(2, result.indexed());
        assertEquals(4, embedder.embedded);
        assertFalse(index.docs.isEmpty());
    }

    @Test
    void blankContentIsNotIndexed() throws Exception {
        memory.store(entry("f1", "   "));

        MemoryIndexSync.SyncResult result = sync.syncNow();

        assertEquals(0, result.indexed());
        assertEquals(0, index.docs.size());
    }

    private static MemoryEntry entry(String id, String content) {
        return new MemoryEntry(id, content, MemoryEntry.MemoryType.FACT, null, 10);
    }

    static class FakeIndex implements MemorySemanticIndex {
        final Map<String, Doc> docs = new LinkedHashMap<>();
        int upsertCalls;
        int deleteCalls;

        @Override
        public List<Hit> search(float[] queryEmbedding, String projectKey, int topK) {
            return List.of();
        }

        @Override
        public List<Doc> snapshot() {
            return new ArrayList<>(docs.values());
        }

        @Override
        public void upsert(List<Upsert> upserts) {
            upsertCalls++;
            for (Upsert upsert : upserts) {
                docs.put(upsert.doc().key(), upsert.doc());
            }
        }

        @Override
        public void delete(List<String> docKeys) {
            deleteCalls++;
            docKeys.forEach(docs::remove);
        }

        @Override
        public void close() {
        }
    }

    static class FakeEmbedder implements MemoryEmbedder {
        String model = "stub:1";
        int embedded;

        @Override
        public float[] embed(String text) {
            embedded++;
            return new float[]{text.length(), 1.0f};
        }

        @Override
        public String model() {
            return model;
        }
    }
}
