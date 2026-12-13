package com.paicli.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 四层判定的分工：规则层不调模型、候选一次交给模型、模型不可用时退回字面阈值、
 * 熔断器在模型判错时关掉模型层。
 */
class MemoryConflictArbiterTest {

    private static final Map<String, String> PROJECT_A = Map.of("scope", "project", "project", "/repo/a");

    /** 字面高度相似（Dice 在 0.8 和 0.99 之间），不是数字版本差异。 */
    private static final String HARD_EXISTING = "提交代码前必须运行 mvn test -Pquick 回归";
    private static final String HARD_INCOMING = "提交代码前必须运行 mvn test -Pquick 全量回归";

    @TempDir
    Path tempDir;

    @Test
    void numericVariantIsConflictWithoutCallingTheModel() {
        RecordingJudge judge = new RecordingJudge(candidate -> true, "版本变了");
        MemoryConflictArbiter arbiter = arbiter(0.8d, 0.6d, judge);

        MemoryConflictArbiter.Decision decision = arbiter.detect(
                fact("b", "项目使用 Java 21"), List.of(fact("a", "项目使用 Java 17")), null);

        assertEquals(1, decision.conflicts().size());
        assertEquals("a", decision.conflicts().get(0).getId());
        assertTrue(judge.calls.isEmpty(), "只差数字版本时不需要模型");
    }

    @Test
    void hardBandCandidateIsSentToTheModelAndCanBeAllowed() {
        RecordingJudge judge = new RecordingJudge(candidate -> false, "只是补充说明");
        MemoryConflictArbiter arbiter = arbiter(0.8d, 0.6d, judge);

        MemoryConflictArbiter.Decision decision = arbiter.detect(
                fact("b", HARD_INCOMING), List.of(fact("a", HARD_EXISTING)), null);

        assertTrue(decision.conflicts().isEmpty(), "模型判不冲突就放行");
        assertEquals(1, decision.similarAllowed().size());
        assertEquals("a", decision.similarAllowed().get(0).getId());
        assertEquals(1, judge.calls.size());
    }

    @Test
    void coarseBandCandidateIsSentToTheModelAndCanConflict() {
        // 硬阈值调到 0.99，让这对候选落进 0.6~0.8 的粗筛带。
        RecordingJudge judge = new RecordingJudge(candidate -> true, "同一个命令的两种写法");
        MemoryConflictArbiter arbiter = arbiter(0.99d, 0.6d, judge);

        MemoryConflictArbiter.Decision decision = arbiter.detect(
                fact("b", HARD_INCOMING), List.of(fact("a", HARD_EXISTING)), null);

        assertEquals(1, decision.conflicts().size());
        assertEquals("同一个命令的两种写法", decision.reasons().get("a"));
        assertEquals(1, judge.calls.size());
    }

    @Test
    void allCandidatesAreJudgedInOneCall() {
        RecordingJudge judge = new RecordingJudge(candidate -> true, "冲突");
        MemoryConflictArbiter arbiter = arbiter(0.8d, 0.6d, judge);
        List<MemoryEntry> existing = List.of(
                fact("a", HARD_EXISTING),
                fact("b", "提交代码前必须运行 mvn test -Pquick 快速回归"),
                fact("c", "提交代码前必须跑一遍 mvn test -Pquick 回归"));

        MemoryConflictArbiter.Decision decision = arbiter.detect(fact("d", HARD_INCOMING), existing, null);

        assertEquals(1, judge.calls.size(), "候选合并成一次调用");
        assertEquals(3, judge.calls.get(0).size());
        assertEquals(3, decision.conflicts().size());
    }

    @Test
    void unavailableJudgeFallsBackToTheHardThreshold() {
        RecordingJudge judge = new RecordingJudge(candidate -> true, "冲突");
        judge.available = false;
        MemoryConflictArbiter arbiter = arbiter(0.8d, 0.6d, judge);

        MemoryConflictArbiter.Decision hard = arbiter.detect(
                fact("b", HARD_INCOMING), List.of(fact("a", HARD_EXISTING)), null);
        assertEquals(1, hard.conflicts().size(), "模型不可用时退回 0.8 硬拦");

        MemoryConflictArbiter arbiterCoarse = arbiter(0.99d, 0.6d, judge);
        MemoryConflictArbiter.Decision coarse = arbiterCoarse.detect(
                fact("b", HARD_INCOMING), List.of(fact("a", HARD_EXISTING)), null);
        assertTrue(coarse.conflicts().isEmpty(), "粗筛带没有模型结论时不拦");
        assertTrue(coarse.similarAllowed().isEmpty());
    }

    @Test
    void withoutJudgeNothingChanges() {
        MemoryConflictArbiter arbiter = new MemoryConflictArbiter(new MemoryConflictDetector(0.8d));

        MemoryConflictArbiter.Decision decision = arbiter.detect(
                fact("b", HARD_INCOMING), List.of(fact("a", HARD_EXISTING)), null);

        assertEquals(1, decision.conflicts().size());
        assertTrue(decision.similarAllowed().isEmpty());
    }

    @Test
    void automaticPathNeverCallsTheModel() {
        RecordingJudge judge = new RecordingJudge(candidate -> false, "不冲突");
        MemoryConflictArbiter arbiter = arbiter(0.8d, 0.6d, judge);

        assertTrue(arbiter.hasConflict(fact("b", HARD_INCOMING), List.of(fact("a", HARD_EXISTING)), null));
        assertTrue(judge.calls.isEmpty(), "自动提取路径只做规则 + 硬阈值");
    }

    @Test
    void breakerOpensWhenTheModelKeepsMissingHardConflicts() {
        MemoryConflictJudgeBreaker breaker = new MemoryConflictJudgeBreaker(
                2, 0.6d, Duration.ofMinutes(30), Instant::now);
        RecordingJudge judge = new RecordingJudge(candidate -> false, "不冲突");
        MemoryConflictArbiter arbiter = new MemoryConflictArbiter(new MemoryConflictDetector(0.8d), breaker);
        arbiter.setJudge(judge);

        arbiter.detect(fact("b", HARD_INCOMING), List.of(fact("a", HARD_EXISTING)), null);
        assertFalse(breaker.isOpen(), "样本不足最小样本量时不评估");
        arbiter.detect(fact("c", HARD_INCOMING), List.of(fact("a", HARD_EXISTING)), null);

        assertTrue(breaker.isOpen(), "硬带连续被放过，漏拦率超限");
        MemoryConflictArbiter.Decision afterOpen = arbiter.detect(
                fact("d", HARD_INCOMING), List.of(fact("a", HARD_EXISTING)), null);
        assertEquals(1, afterOpen.conflicts().size(), "熔断后退回字面硬阈值");
        assertEquals(2, judge.calls.size(), "熔断后不再调模型");
    }

    @Test
    void breakerProbesAfterCooldownAndClosesWhenTheProbeLooksGood() {
        AtomicReference<Instant> clock = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        MemoryConflictJudgeBreaker breaker = new MemoryConflictJudgeBreaker(
                2, 0.6d, Duration.ofMinutes(30), clock::get);

        breaker.recordHardBand(2, 2);
        assertTrue(breaker.isOpen());
        assertFalse(breaker.allowsJudge(), "冷却期内不放行");

        clock.set(Instant.parse("2026-01-01T00:31:00Z"));
        assertTrue(breaker.allowsJudge(), "冷却期过后放一次试探");
        assertFalse(breaker.allowsJudge(), "试探期间只放一次");

        breaker.recordHardBand(2, 0);
        assertFalse(breaker.isOpen(), "试探结果正常就恢复");
        assertTrue(breaker.allowsJudge());
    }

    @Test
    void userOverrideCountsAsFalseAlarm() {
        MemoryConflictJudgeBreaker breaker = new MemoryConflictJudgeBreaker(
                2, 0.4d, Duration.ofMinutes(30), Instant::now);
        RecordingJudge judge = new RecordingJudge(candidate -> true, "冲突");
        MemoryConflictArbiter arbiter = new MemoryConflictArbiter(new MemoryConflictDetector(0.8d), breaker);
        arbiter.setJudge(judge);
        MemoryEntry incoming = fact("b", HARD_INCOMING);

        MemoryConflictArbiter.Decision decision = arbiter.detect(incoming, List.of(fact("a", HARD_EXISTING)), null);
        assertEquals(1, decision.conflicts().size());
        assertFalse(breaker.isOpen());

        arbiter.recordUserOverride(incoming);

        assertTrue(breaker.isOpen(), "模型判冲突但用户选择两条都留，记为误报");
    }

    @Test
    void writeReportsSimilarEntriesWhenTheModelAllowsThem() {
        LongTermMemory memory = new LongTermMemory(tempDir.toFile(), new MemoryConflictDetector(0.8d));
        memory.store(fact("a", HARD_EXISTING));
        memory.setConflictJudge(new RecordingJudge(candidate -> false, "只是补充说明"));

        MemoryWriteResult result = memory.write(fact("b", HARD_INCOMING), null, false, "/repo/a");

        assertEquals(MemoryWriteResult.Status.STORED, result.status());
        assertEquals(1, result.similarAllowed().size());
        assertTrue(result.describe().contains("字面相似"), result.describe());
        assertTrue(result.describe().contains("/memory replace a"), result.describe());
    }

    @Test
    void automaticWriteIgnoresTheModelLayer() {
        LongTermMemory memory = new LongTermMemory(tempDir.toFile(), new MemoryConflictDetector(0.8d));
        memory.store(fact("a", HARD_EXISTING));
        RecordingJudge judge = new RecordingJudge(candidate -> false, "不冲突");
        memory.setConflictJudge(judge);

        assertFalse(memory.writeAutomatic(fact("b", HARD_INCOMING)));
        assertTrue(judge.calls.isEmpty());
    }

    @Test
    void conflictResultCarriesTheModelReason() {
        LongTermMemory memory = new LongTermMemory(tempDir.toFile(), new MemoryConflictDetector(0.8d));
        memory.store(fact("a", HARD_EXISTING));
        memory.setConflictJudge(new RecordingJudge(candidate -> true, "同一个命令的两种写法"));

        MemoryWriteResult result = memory.write(fact("b", HARD_INCOMING), null, false, "/repo/a");

        assertEquals(MemoryWriteResult.Status.CONFLICT, result.status());
        assertEquals("同一个命令的两种写法", result.conflictReasons().get("a"));
        assertTrue(result.describe().contains("判断理由"), result.describe());
    }

    private static MemoryConflictArbiter arbiter(double hard, double coarse, MemoryConflictJudge judge) {
        MemoryConflictArbiter arbiter = new MemoryConflictArbiter(new MemoryConflictDetector(hard, coarse));
        arbiter.setJudge(judge);
        return arbiter;
    }

    private static MemoryEntry fact(String id, String content) {
        return new MemoryEntry(id, content, MemoryEntry.MemoryType.FACT, PROJECT_A,
                MemoryEntry.estimateTokens(content));
    }

    /** 记录调用次数和候选数量，可切换成"不可用"。 */
    private static final class RecordingJudge implements MemoryConflictJudge {
        private final java.util.function.Predicate<MemoryEntry> conflict;
        private final String reason;
        private final List<List<MemoryEntry>> calls = new ArrayList<>();
        private boolean available = true;

        private RecordingJudge(java.util.function.Predicate<MemoryEntry> conflict, String reason) {
            this.conflict = conflict;
            this.reason = reason;
        }

        @Override
        public Optional<List<Verdict>> judge(MemoryEntry incoming, List<MemoryEntry> candidates) {
            calls.add(List.copyOf(candidates));
            if (!available) {
                return Optional.empty();
            }
            return Optional.of(candidates.stream()
                    .map(candidate -> new Verdict(candidate.getId(), conflict.test(candidate), reason))
                    .toList());
        }
    }
}
