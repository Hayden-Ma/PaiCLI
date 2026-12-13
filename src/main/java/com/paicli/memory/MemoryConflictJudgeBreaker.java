package com.paicli.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.Supplier;

/**
 * 模型精判层的熔断器：模型"调得通但判得烂"时自动关掉模型层，退回字面硬阈值。
 *
 * <p>兜底只能覆盖"模型调不通"，覆盖不了"模型判错"，所以这里盯两个指标，都用滑动窗口，
 * 样本不足最小样本量时不评估（记忆只有几十条，样本天然稀疏）：</p>
 * <ul>
 *   <li>漏拦率：字面已经够硬（只差数字版本，或 Dice ≥ 硬阈值）的候选里，模型判"不冲突"的比例</li>
 *   <li>误报率：模型判"冲突"的候选里，用户最后选择两条都保留（{@code --force}）的比例</li>
 * </ul>
 *
 * <p>任一指标超过上限就熔断；冷却期过后放一次试探，试探结果仍然超限就继续熔断。
 * 状态只在本进程内保留，不落盘。</p>
 */
final class MemoryConflictJudgeBreaker {

    private static final Logger log = LoggerFactory.getLogger(MemoryConflictJudgeBreaker.class);

    static final int DEFAULT_MIN_SAMPLES = 20;
    static final double DEFAULT_MAX_RATE = 0.6d;
    static final Duration DEFAULT_COOLDOWN = Duration.ofMinutes(30);
    static final String MIN_SAMPLES_PROPERTY = "paicli.memory.conflict.judge.breaker.min.samples";
    static final String MAX_RATE_PROPERTY = "paicli.memory.conflict.judge.breaker.max.rate";
    static final String COOLDOWN_PROPERTY = "paicli.memory.conflict.judge.breaker.cooldown.seconds";

    private static final int WINDOW_SIZE = 50;

    private final Deque<Boolean> hardBand = new ArrayDeque<>();
    private final Deque<Boolean> modelConflicts = new ArrayDeque<>();
    private final int minSamples;
    private final double maxRate;
    private final Duration cooldown;
    private final Supplier<Instant> clock;

    private Instant openedAt;
    private boolean probing;

    MemoryConflictJudgeBreaker() {
        this(configuredMinSamples(), configuredMaxRate(), configuredCooldown(), Instant::now);
    }

    MemoryConflictJudgeBreaker(int minSamples, double maxRate, Duration cooldown, Supplier<Instant> clock) {
        this.minSamples = Math.max(1, minSamples);
        this.maxRate = maxRate > 0d && maxRate <= 1d ? maxRate : DEFAULT_MAX_RATE;
        this.cooldown = cooldown == null || cooldown.isNegative() ? DEFAULT_COOLDOWN : cooldown;
        this.clock = clock;
    }

    /** 模型层现在能不能用：没熔断就直接用；熔断后过了冷却期放一次试探。 */
    synchronized boolean allowsJudge() {
        if (openedAt == null) {
            return true;
        }
        if (probing) {
            return false;
        }
        if (Duration.between(openedAt, clock.get()).compareTo(cooldown) < 0) {
            return false;
        }
        probing = true;
        return true;
    }

    /** 硬带候选的判定结果：total 是交给模型的硬带候选数，missed 是其中模型放过的数。 */
    synchronized void recordHardBand(int total, int missed) {
        for (int i = 0; i < total; i++) {
            push(hardBand, i < missed);
        }
        evaluate();
    }

    /** 模型判为冲突的候选数；它们后面是否被用户否掉，由 {@link #recordUserOverride(int)} 补上。 */
    synchronized void recordModelConflict(int total) {
        for (int i = 0; i < total; i++) {
            push(modelConflicts, false);
        }
    }

    /** 用户对模型判的冲突选择"两条都保留"，记 count 次误报。 */
    synchronized void recordUserOverride(int count) {
        for (int i = 0; i < count; i++) {
            push(modelConflicts, true);
        }
        evaluate();
    }

    /** 试探调用没拿到结论：继续熔断，从现在重新计冷却。 */
    synchronized void recordUnavailable() {
        if (probing) {
            probing = false;
            openedAt = clock.get();
        }
    }

    synchronized boolean isOpen() {
        return openedAt != null;
    }

    synchronized String describe() {
        if (openedAt == null) {
            return "正常";
        }
        return probing ? "熔断中（试探一次）" : "熔断中（冷却到 " + openedAt.plus(cooldown) + "）";
    }

    private void evaluate() {
        double missRate = rate(hardBand);
        double falseAlarmRate = rate(modelConflicts);
        boolean overLimit = missRate > maxRate || falseAlarmRate > maxRate;
        if (overLimit) {
            boolean wasOpen = openedAt != null;
            openedAt = clock.get();
            probing = false;
            if (!wasOpen) {
                log.warn("记忆冲突模型精判被熔断（漏拦率 {}，误报率 {}），退回字面阈值",
                        String.format("%.2f", missRate), String.format("%.2f", falseAlarmRate));
            }
            return;
        }
        if (probing) {
            // 试探通过：清空窗口重新统计。
            hardBand.clear();
            modelConflicts.clear();
            probing = false;
            openedAt = null;
            log.info("记忆冲突模型精判试探通过，恢复启用");
        }
    }

    /** 样本不足最小样本量时返回 0，不参与评估。 */
    private double rate(Deque<Boolean> window) {
        if (window.size() < minSamples) {
            return 0d;
        }
        long bad = window.stream().filter(Boolean::booleanValue).count();
        return (double) bad / window.size();
    }

    private static void push(Deque<Boolean> window, boolean bad) {
        window.addLast(bad);
        while (window.size() > WINDOW_SIZE) {
            window.removeFirst();
        }
    }

    private static int configuredMinSamples() {
        String raw = System.getProperty(MIN_SAMPLES_PROPERTY);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MIN_SAMPLES;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            return value > 0 ? value : DEFAULT_MIN_SAMPLES;
        } catch (NumberFormatException e) {
            return DEFAULT_MIN_SAMPLES;
        }
    }

    private static double configuredMaxRate() {
        String raw = System.getProperty(MAX_RATE_PROPERTY);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MAX_RATE;
        }
        try {
            double value = Double.parseDouble(raw.trim());
            return value > 0d && value <= 1d ? value : DEFAULT_MAX_RATE;
        } catch (NumberFormatException e) {
            return DEFAULT_MAX_RATE;
        }
    }

    private static Duration configuredCooldown() {
        String raw = System.getProperty(COOLDOWN_PROPERTY);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_COOLDOWN;
        }
        try {
            long seconds = Long.parseLong(raw.trim());
            return seconds > 0 ? Duration.ofSeconds(seconds) : DEFAULT_COOLDOWN;
        } catch (NumberFormatException e) {
            return DEFAULT_COOLDOWN;
        }
    }
}
