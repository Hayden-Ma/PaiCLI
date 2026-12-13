package com.paicli.memory;

import com.paicli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型精判层：严格解析、一次调用判完所有候选、失败一律当作不可用。
 */
class LlmMemoryConflictJudgeTest {

    private static final Map<String, String> PROJECT_A = Map.of("scope", "project", "project", "/repo/a");

    @Test
    void parsesOnlyCompleteResults() {
        List<MemoryEntry> candidates = List.of(fact("a", "项目使用 Java 17"), fact("b", "项目使用 Maven"));

        Optional<List<MemoryConflictJudge.Verdict>> parsed = LlmMemoryConflictJudge.parse(
                "{\"results\":[{\"id\":\"a\",\"conflict\":true,\"reason\":\"版本变了\"},"
                        + "{\"id\":\"b\",\"conflict\":false,\"reason\":\"无关\"}]}",
                candidates);

        assertTrue(parsed.isPresent());
        assertEquals(2, parsed.get().size());
        assertTrue(parsed.get().get(0).conflict());
        assertEquals("版本变了", parsed.get().get(0).reason());
        assertFalse(parsed.get().get(1).conflict());
    }

    @Test
    void rejectsAnythingThatIsNotACompleteResult() {
        List<MemoryEntry> candidates = List.of(fact("a", "项目使用 Java 17"), fact("b", "项目使用 Maven"));

        assertTrue(LlmMemoryConflictJudge.parse(null, candidates).isEmpty());
        assertTrue(LlmMemoryConflictJudge.parse("", candidates).isEmpty());
        assertTrue(LlmMemoryConflictJudge.parse("我觉得不冲突", candidates).isEmpty());
        assertTrue(LlmMemoryConflictJudge.parse("{\"results\":[]}", candidates).isEmpty(), "少一条结论");
        assertTrue(LlmMemoryConflictJudge.parse(
                "{\"results\":[{\"id\":\"a\",\"conflict\":true}]}", candidates).isEmpty(), "缺 b 的结论");
        assertTrue(LlmMemoryConflictJudge.parse(
                "{\"results\":[{\"id\":\"a\",\"conflict\":\"yes\"},{\"id\":\"b\",\"conflict\":false}]}",
                candidates).isEmpty(), "conflict 不是布尔值");
        assertTrue(LlmMemoryConflictJudge.parse(
                "{\"results\":[{\"id\":\"x\",\"conflict\":true},{\"id\":\"b\",\"conflict\":false}]}",
                candidates).isEmpty(), "id 对不上");
    }

    @Test
    void judgesAllCandidatesInOneCallWithoutTools() {
        ScriptedClient client = new ScriptedClient(messages ->
                "{\"results\":[{\"id\":\"a\",\"conflict\":true,\"reason\":\"版本变了\"},"
                        + "{\"id\":\"b\",\"conflict\":false,\"reason\":\"无关\"}]}");
        AtomicInteger usageCalls = new AtomicInteger();
        LlmMemoryConflictJudge judge = new LlmMemoryConflictJudge(() -> client, Duration.ofSeconds(5),
                (input, output, cached) -> usageCalls.incrementAndGet());

        Optional<List<MemoryConflictJudge.Verdict>> verdicts =
                judge.judge(fact("c", "项目使用 Java 21"), List.of(fact("a", "项目使用 Java 17"), fact("b", "项目使用 Maven")));

        assertTrue(verdicts.isPresent());
        assertEquals(2, verdicts.get().size());
        assertEquals(1, client.requests.size(), "所有候选合并成一次调用");
        assertEquals(2, client.requests.get(0).size(), "只有系统提示和一条审查请求");
        assertEquals("system", client.requests.get(0).get(0).role());
        String payload = client.requests.get(0).get(1).content();
        assertTrue(payload.contains("项目使用 Java 21"), payload);
        assertTrue(payload.contains("项目使用 Java 17"), payload);
        assertTrue(client.toolsSeen.stream().allMatch(tools -> tools == null || tools.isEmpty()), "审查请求不能暴露工具");
        assertEquals(1, usageCalls.get(), "token 用量要记账");
    }

    @Test
    void cachesSuccessfulVerdicts() {
        ScriptedClient client = new ScriptedClient(messages ->
                "{\"results\":[{\"id\":\"a\",\"conflict\":false,\"reason\":\"无关\"}]}");
        LlmMemoryConflictJudge judge = new LlmMemoryConflictJudge(() -> client);

        judge.judge(fact("b", "项目使用 Java 21"), List.of(fact("a", "项目使用 Java 17")));
        judge.judge(fact("b", "项目使用 Java 21"), List.of(fact("a", "项目使用 Java 17")));

        assertEquals(1, client.requests.size(), "同一对内容只判一次");
    }

    @Test
    void failuresAreReportedAsUnavailable() {
        LlmMemoryConflictJudge throwing = new LlmMemoryConflictJudge(
                () -> new ScriptedClient(messages -> {
                    throw new IllegalStateException("boom");
                }));
        LlmMemoryConflictJudge unavailable = new LlmMemoryConflictJudge(() -> null);
        LlmMemoryConflictJudge garbage = new LlmMemoryConflictJudge(
                () -> new ScriptedClient(messages -> "我觉得不冲突"));

        assertTrue(throwing.judge(fact("b", "x"), List.of(fact("a", "y"))).isEmpty());
        assertTrue(unavailable.judge(fact("b", "x"), List.of(fact("a", "y"))).isEmpty());
        assertTrue(garbage.judge(fact("b", "x"), List.of(fact("a", "y"))).isEmpty());
    }

    @Test
    void timeoutIsReportedAsUnavailable() {
        ScriptedClient slow = new ScriptedClient(messages -> {
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "{\"results\":[{\"id\":\"a\",\"conflict\":false,\"reason\":\"太迟了\"}]}";
        });
        LlmMemoryConflictJudge judge = new LlmMemoryConflictJudge(() -> slow, Duration.ofMillis(100), null);

        assertTrue(judge.judge(fact("b", "x"), List.of(fact("a", "y"))).isEmpty());
    }

    @Test
    void isDisabledByDefault() {
        assertFalse(LlmMemoryConflictJudge.enabled(), "默认关闭，评测和无头任务不会多出模型调用");
    }

    private static MemoryEntry fact(String id, String content) {
        return new MemoryEntry(id, content, MemoryEntry.MemoryType.FACT, PROJECT_A,
                MemoryEntry.estimateTokens(content));
    }

    private static final class ScriptedClient implements LlmClient {
        private final Function<List<Message>, String> answer;
        private final List<List<Message>> requests = new ArrayList<>();
        private final List<List<Tool>> toolsSeen = new ArrayList<>();

        private ScriptedClient(Function<List<Message>, String> answer) {
            this.answer = answer;
        }

        @Override
        public synchronized ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            requests.add(List.copyOf(messages));
            toolsSeen.add(tools);
            return new ChatResponse("assistant", answer.apply(messages), null, 10, 5);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
            return chat(messages, tools);
        }

        @Override
        public String getModelName() {
            return "conflict-judge-test";
        }

        @Override
        public String getProviderName() {
            return "test";
        }
    }
}
