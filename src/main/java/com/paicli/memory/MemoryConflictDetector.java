package com.paicli.memory;

import java.util.HashMap;
import java.util.Map;

/**
 * 长期记忆写入时的冲突检测器。
 *
 * <p>与 {@link MemoryDeduplicator} 分工：去重器只合并格式差异，数字、版本不同的事实会被保留；
 * 冲突检测器专门找出“同一去重域里高度相似、但不是重复”的条目——它们大概率是同一件事的
 * 新旧两个版本（例如“项目用 Java 17”和“项目用 Java 21”）。检测结果只用于阻止静默写入并把
 * 两条都交给用户决定，不会自动覆盖或删除任何一条。</p>
 */
final class MemoryConflictDetector {
    static final double DEFAULT_SIMILARITY_THRESHOLD = 0.8d;
    static final String THRESHOLD_PROPERTY = "paicli.memory.conflict.threshold";
    static final String THRESHOLD_ENV = "PAICLI_MEMORY_CONFLICT_THRESHOLD";

    /** 粗筛阈值：过了它才值得交给模型精判，本身不等于冲突。 */
    static final double DEFAULT_COARSE_THRESHOLD = 0.6d;
    static final String COARSE_THRESHOLD_PROPERTY = "paicli.memory.conflict.coarse.threshold";
    static final String COARSE_THRESHOLD_ENV = "PAICLI_MEMORY_CONFLICT_COARSE_THRESHOLD";

    /** 数字/版本号掩码占位符，用私有区字符避免和正文撞车。 */
    private static final String NUMBER_MASK = "\uE000";

    /** 两条记忆的关系。 */
    enum Relation {
        /** 无关，或者本来就是重复（重复由去重器处理） */
        NONE,
        /** 字面有点像但不够硬，只有粗筛过了，交给模型判断 */
        CANDIDATE,
        /** 字面高度相似，达到硬阈值 */
        SIMILAR,
        /** 只差数字或版本号，最确定的一类 */
        NUMERIC_VARIANT
    }

    /** 一次比较的结果：关系加上字面相似度（排序和粗筛用）。 */
    record Match(Relation relation, double dice) {
        boolean isConflict() {
            return relation == Relation.NUMERIC_VARIANT || relation == Relation.SIMILAR;
        }
    }

    private final double similarityThreshold;
    private final double coarseThreshold;

    MemoryConflictDetector(double similarityThreshold) {
        this(similarityThreshold, DEFAULT_COARSE_THRESHOLD);
    }

    MemoryConflictDetector(double similarityThreshold, double coarseThreshold) {
        this.similarityThreshold = similarityThreshold;
        // 粗筛阈值不能高于硬阈值，否则粗筛带会被硬阈值吃掉。
        this.coarseThreshold = Math.min(coarseThreshold, similarityThreshold);
    }

    static MemoryConflictDetector fromConfiguration() {
        return new MemoryConflictDetector(configuredThreshold(), configuredCoarseThreshold());
    }

    boolean isConflict(MemoryEntry existing, MemoryEntry incoming) {
        return match(existing, incoming).isConflict();
    }

    Match match(MemoryEntry existing, MemoryEntry incoming) {
        if (!MemoryDeduplicator.sameDomain(existing, incoming)) {
            return new Match(Relation.NONE, 0d);
        }
        if (MemoryDeduplicator.isDuplicate(existing, incoming)) {
            return new Match(Relation.NONE, 0d);
        }
        String left = MemoryDeduplicator.canonicalize(existing.getContent());
        String right = MemoryDeduplicator.canonicalize(incoming.getContent());
        if (left.isEmpty() || right.isEmpty()) {
            return new Match(Relation.NONE, 0d);
        }
        if (isNumericVariant(left, right)) {
            return new Match(Relation.NUMERIC_VARIANT, 1d);
        }
        double dice = bigramDice(left, right);
        if (dice >= similarityThreshold) {
            return new Match(Relation.SIMILAR, dice);
        }
        if (dice >= coarseThreshold) {
            return new Match(Relation.CANDIDATE, dice);
        }
        return new Match(Relation.NONE, dice);
    }

    /** 只有数字或版本号不同，其余文字完全一致。 */
    static boolean isNumericVariant(String left, String right) {
        String maskedLeft = maskNumbers(left);
        String maskedRight = maskNumbers(right);
        return maskedLeft.contains(NUMBER_MASK) && maskedLeft.equals(maskedRight);
    }

    /** 字符二元组 Dice 系数：2|A∩B| / (|A|+|B|)，按多重集计数。 */
    static double bigramDice(String left, String right) {
        Map<String, Integer> leftGrams = bigrams(left);
        Map<String, Integer> rightGrams = bigrams(right);
        int leftTotal = leftGrams.values().stream().mapToInt(Integer::intValue).sum();
        int rightTotal = rightGrams.values().stream().mapToInt(Integer::intValue).sum();
        if (leftTotal == 0 || rightTotal == 0) {
            return 0d;
        }
        int shared = 0;
        for (Map.Entry<String, Integer> gram : leftGrams.entrySet()) {
            shared += Math.min(gram.getValue(), rightGrams.getOrDefault(gram.getKey(), 0));
        }
        return 2d * shared / (leftTotal + rightTotal);
    }

    private static String maskNumbers(String canonical) {
        return canonical.replaceAll("\\d+(?:\\.\\d+)*", NUMBER_MASK);
    }

    private static Map<String, Integer> bigrams(String text) {
        int[] codePoints = text.codePoints().toArray();
        Map<String, Integer> grams = new HashMap<>();
        for (int i = 0; i + 1 < codePoints.length; i++) {
            String gram = new String(codePoints, i, 2);
            grams.merge(gram, 1, Integer::sum);
        }
        return grams;
    }

    private static double configuredThreshold() {
        return configured(THRESHOLD_PROPERTY, THRESHOLD_ENV, DEFAULT_SIMILARITY_THRESHOLD);
    }

    private static double configuredCoarseThreshold() {
        return configured(COARSE_THRESHOLD_PROPERTY, COARSE_THRESHOLD_ENV, DEFAULT_COARSE_THRESHOLD);
    }

    private static double configured(String property, String env, double fallback) {
        String raw = System.getProperty(property);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(env);
        }
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            double value = Double.parseDouble(raw.trim());
            return value > 0d && value <= 1d ? value : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
