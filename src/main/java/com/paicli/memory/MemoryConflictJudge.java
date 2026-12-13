package com.paicli.memory;

import java.util.List;
import java.util.Optional;

/**
 * 记忆冲突的模型精判层。
 *
 * <p>它只回答"这条已有记忆和新内容是不是同一事实的新旧版本"，不做任何写入决定：
 * 判为冲突的候选仍然交给用户选，判为不冲突的才放行。字面检测（数字版本规则 + Dice）
 * 已经能拦住最确定的那部分，这一层负责把字面像但语义不一定冲突的候选分清楚。</p>
 *
 * <p>不可用（未启用、超时、异常、输出不是约定格式）时返回 {@link Optional#empty()}，
 * 调用方退回字面硬阈值，不会因为模型层挂掉而放行或阻塞写入。</p>
 */
public interface MemoryConflictJudge {

    /** 一条候选的结论。 */
    record Verdict(String existingId, boolean conflict, String reason) {
    }

    /** 一次调用判完所有候选；任何一条拿不到结论都算不可用。 */
    Optional<List<Verdict>> judge(MemoryEntry incoming, List<MemoryEntry> candidates);
}
