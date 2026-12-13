package com.paicli.memory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 语义记忆索引开关：默认跟随 RAG_STORE=es，PAICLI_MEMORY_STORE=local 可以强制关掉。
 */
class MemoryIndexesTest {

    private String previousMemoryStore;
    private String previousRagStore;

    @AfterEach
    void restore() {
        restoreProperty(MemoryIndexes.STORE_PROPERTY, previousMemoryStore);
        restoreProperty(MemoryIndexes.RAG_STORE_PROPERTY, previousRagStore);
        previousMemoryStore = null;
        previousRagStore = null;
    }

    @Test
    void semanticEnabledFollowsRagStore() {
        assertFalse(MemoryIndexes.semanticEnabled("auto", "sqlite"));
        assertFalse(MemoryIndexes.semanticEnabled(null, null));
        assertTrue(MemoryIndexes.semanticEnabled("auto", "es"));
        assertTrue(MemoryIndexes.semanticEnabled("auto", "elasticsearch"));
        assertTrue(MemoryIndexes.semanticEnabled("es", "sqlite"));
        assertFalse(MemoryIndexes.semanticEnabled("local", "es"));
        assertFalse(MemoryIndexes.semanticEnabled("off", "es"));
    }

    @Test
    void createReturnsNullWhenMemoryStoreIsLocal() {
        rememberProperties();
        System.setProperty(MemoryIndexes.STORE_PROPERTY, "local");
        System.setProperty(MemoryIndexes.RAG_STORE_PROPERTY, "es");

        assertNull(MemoryIndexes.create());
    }

    @Test
    void createReturnsEsIndexWhenExplicitlyEnabled() {
        rememberProperties();
        System.setProperty(MemoryIndexes.STORE_PROPERTY, "es");

        try (MemorySemanticIndex index = MemoryIndexes.create()) {
            assertInstanceOf(EsMemoryIndex.class, index);
        }
    }

    private void rememberProperties() {
        if (previousMemoryStore == null) {
            previousMemoryStore = System.getProperty(MemoryIndexes.STORE_PROPERTY);
        }
        if (previousRagStore == null) {
            previousRagStore = System.getProperty(MemoryIndexes.RAG_STORE_PROPERTY);
        }
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
