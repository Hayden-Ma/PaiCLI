package com.paicli.memory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 记忆冲突的四层判定：数字版本规则 → Dice 粗筛 → 模型精判 → 字面硬阈值兜底。
 *
 * <p>第一层最确定（只差数字或版本号），直接算冲突，不交给模型；第二层只负责把候选捞出来；
 * 第三层让模型区分"同一事实的新旧版本"和"只是话题相关"；模型不可用、被熔断或没给结论时，
 * 第四层退回原来的字面硬阈值。</p>
 *
 * <p>模型只做筛选，不做决定：判为冲突的候选仍然交给用户选，判为不冲突的才放行，
 * 放行时把相似的旧条目带出去提示用户。</p>
 */
final class MemoryConflictArbiter {

    /** 一次判定的结果。 */
    record Decision(List<MemoryEntry> conflicts, Map<String, String> reasons, List<MemoryEntry> similarAllowed) {
    }

    private record Scored(MemoryEntry entry, boolean hard, double dice) {
    }

    /** 记住"模型判过冲突"的新内容，用于把用户后来的 --force 认成误报。 */
    private static final int MAX_FLAGGED_CONTENTS = 50;

    private final MemoryConflictDetector detector;
    private final MemoryConflictJudgeBreaker breaker;
    private final Map<String, Integer> flaggedContents = new LinkedHashMap<>();
    private volatile MemoryConflictJudge judge;

    MemoryConflictArbiter(MemoryConflictDetector detector) {
        this(detector, new MemoryConflictJudgeBreaker());
    }

    MemoryConflictArbiter(MemoryConflictDetector detector, MemoryConflictJudgeBreaker breaker) {
        this.detector = detector;
        this.breaker = breaker;
    }

    void setJudge(MemoryConflictJudge judge) {
        this.judge = judge;
    }

    boolean judgeEnabled() {
        return judge != null;
    }

    MemoryConflictJudgeBreaker breaker() {
        return breaker;
    }

    /** 自动提取路径：只做规则 + 硬阈值，不调模型。 */
    boolean hasConflict(MemoryEntry incoming, Collection<MemoryEntry> existing, String excludedId) {
        for (MemoryEntry candidate : existing) {
            if (candidate.getId().equals(excludedId)) {
                continue;
            }
            if (detector.match(candidate, incoming).isConflict()) {
                return true;
            }
        }
        return false;
    }

    /** 显式写入路径的冲突判定。 */
    Decision detect(MemoryEntry incoming, Collection<MemoryEntry> existing, String excludedId) {
        List<MemoryEntry> conflicts = new ArrayList<>();
        Map<String, String> reasons = new LinkedHashMap<>();
        List<MemoryEntry> similarAllowed = new ArrayList<>();
        List<Scored> pool = new ArrayList<>();

        for (MemoryEntry candidate : existing) {
            if (candidate.getId().equals(excludedId)) {
                continue;
            }
            MemoryConflictDetector.Match match = detector.match(candidate, incoming);
            if (match.relation() == MemoryConflictDetector.Relation.NUMERIC_VARIANT) {
                // 只差数字或版本号，最确定的一类，直接算冲突，不浪费一次模型调用。
                conflicts.add(candidate);
            } else if (match.relation() != MemoryConflictDetector.Relation.NONE) {
                pool.add(new Scored(candidate, match.isConflict(), match.dice()));
            }
        }

        pool.sort(Comparator.comparingDouble(Scored::dice).reversed());
        int limit = LlmMemoryConflictJudge.MAX_CANDIDATES;
        List<Scored> judged = pool.size() > limit ? pool.subList(0, limit) : pool;
        List<Scored> unjudged = pool.size() > limit ? pool.subList(limit, pool.size()) : List.of();

        Map<String, MemoryConflictJudge.Verdict> verdicts = Map.of();
        MemoryConflictJudge active = judge;
        if (active != null && !judged.isEmpty() && breaker.allowsJudge()) {
            Optional<List<MemoryConflictJudge.Verdict>> result =
                    active.judge(incoming, judged.stream().map(Scored::entry).toList());
            if (result.isPresent()) {
                verdicts = byId(result.get());
            } else {
                breaker.recordUnavailable();
            }
        }

        int hardTotal = 0;
        int hardMissed = 0;
        int modelConflicts = 0;
        for (Scored scored : judged) {
            MemoryConflictJudge.Verdict verdict = verdicts.get(scored.entry().getId());
            if (verdict == null) {
                // 没有模型结论（未启用、熔断或不可用）：退回字面硬阈值。
                if (scored.hard()) {
                    conflicts.add(scored.entry());
                }
                continue;
            }
            if (scored.hard()) {
                hardTotal++;
            }
            if (verdict.conflict()) {
                conflicts.add(scored.entry());
                modelConflicts++;
                if (!verdict.reason().isBlank()) {
                    reasons.put(scored.entry().getId(), verdict.reason());
                }
            } else {
                similarAllowed.add(scored.entry());
                if (scored.hard()) {
                    hardMissed++;
                }
            }
        }
        for (Scored scored : unjudged) {
            // 超出候选上限、没交给模型的部分按字面硬阈值处理。
            if (scored.hard()) {
                conflicts.add(scored.entry());
            }
        }

        if (!verdicts.isEmpty()) {
            breaker.recordHardBand(hardTotal, hardMissed);
            breaker.recordModelConflict(modelConflicts);
            if (modelConflicts > 0) {
                rememberFlagged(incoming, modelConflicts);
            }
        }

        conflicts.sort(Comparator.comparing(MemoryEntry::getTimestamp));
        similarAllowed.sort(Comparator.comparing(MemoryEntry::getTimestamp));
        return new Decision(List.copyOf(conflicts), Map.copyOf(reasons), List.copyOf(similarAllowed));
    }

    /** 用户对模型判的冲突选择"两条都保留"：按之前判冲突的条数记误报。 */
    void recordUserOverride(MemoryEntry incoming) {
        Integer flagged = flaggedContents.remove(MemoryDeduplicator.canonicalize(incoming.getContent()));
        if (flagged != null && flagged > 0) {
            breaker.recordUserOverride(flagged);
        }
    }

    private void rememberFlagged(MemoryEntry incoming, int count) {
        String key = MemoryDeduplicator.canonicalize(incoming.getContent());
        flaggedContents.remove(key);
        flaggedContents.put(key, count);
        while (flaggedContents.size() > MAX_FLAGGED_CONTENTS) {
            Iterator<String> iterator = flaggedContents.keySet().iterator();
            iterator.next();
            iterator.remove();
        }
    }

    private static Map<String, MemoryConflictJudge.Verdict> byId(List<MemoryConflictJudge.Verdict> verdicts) {
        Map<String, MemoryConflictJudge.Verdict> byId = new HashMap<>();
        for (MemoryConflictJudge.Verdict verdict : verdicts) {
            byId.put(verdict.existingId(), verdict);
        }
        return byId;
    }
}
