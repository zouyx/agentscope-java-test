package io.agentscope.e2e.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.e2e.support.E2eTestSupport;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class ConversationMemoryIT extends E2eTestSupport {
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(60);
    private static final String PROJECT_CODE_QUESTION =
            "Read my earlier user messages in this conversation. If I supplied a project code, "
                    + "reply only CODE= followed immediately by the latest exact code I supplied. "
                    + "Never return CODE= without a value. Do not guess. "
                    + "If I never supplied a project code, reply only UNKNOWN.";
    private static final String MEMORY_PROMPT = """
            Remember the latest project code explicitly supplied by the user in this conversation.
            No project code is known until a user message explicitly supplies one.
            Never invent a code or use an example or default code.
            Respond to the latest user message:
            - If it supplies a project code, remember it, replacing any older code, and confirm briefly.
            - If it asks for the current project code, reply only CODE= immediately followed by the
              remembered code. If no code was supplied, reply only UNKNOWN. The question itself
              does not supply a code. An empty CODE= is invalid; use UNKNOWN when no code is known.
              Do not add angle brackets, placeholders, or extra text.
            - For any other request, follow that request without changing the remembered code.
            """;
    private static final String CONCURRENT_MEMORY_PROMPT = """
            Remember the latest project code explicitly supplied by the user in this conversation.
            No project code is known until a user message explicitly supplies one.
            Never invent a code or use an example or default code.
            Respond to the latest user message:
            - If it supplies a project code, remember it and reply only SAVED= immediately followed
              by that exact code. Do not add angle brackets, placeholders, or extra text.
            - If it asks for the current project code, reply only CODE= immediately followed by the
              remembered code. If no code was supplied, reply only UNKNOWN. The question itself
              does not supply a code. An empty CODE= is invalid; use UNKNOWN when no code is known.
              Do not add angle brackets, placeholders, or extra text.
            - For any other request, follow that request without changing the remembered code.
            """;

    @Test
    @Timeout(120)
    void shouldRecallFactFromPreviousTurn() {
        String code = uniqueCode("ORBIT");
        ReActAgent agent = createMemoryAgent("recall-agent");

        assertText(agent, "Remember that my project code is " + code + ".");
        String recalled = assertText(agent, PROJECT_CODE_QUESTION);

        assertEquals("CODE=" + code, recalled.trim(), () -> "Unexpected recall: " + recalled);
        assertFalse(recalled.contains("UNKNOWN"), () -> "Agent forgot the code: " + recalled);
    }

    @Test
    @Timeout(60)
    void shouldIsolateMemoryBetweenAgents() {
        String code = uniqueCode("ORBIT");
        ReActAgent agentA = createMemoryAgent("isolation-agent-a");
        ReActAgent agentB = createMemoryAgent("isolation-agent-b");

        assertText(agentA, "Remember that my project code is " + code + ".");
        String agentBReply = assertText(agentB, PROJECT_CODE_QUESTION);
        String agentAReply = assertText(agentA, PROJECT_CODE_QUESTION);

        assertEquals("UNKNOWN", agentBReply.trim(),
                () -> "Independent agent unexpectedly knew a code: " + agentBReply);
        assertFalse(agentBReply.contains(code),
                () -> "Project code leaked to an independent agent: " + agentBReply);
        assertEquals("CODE=" + code, agentAReply.trim(),
                () -> "Original agent did not retain its code: " + agentAReply);
    }

    @Test
    @Timeout(150)
    void shouldIsolateConcurrentCallsAcrossAgents() throws Exception {
        int agentCount = 2;
        List<String> codes = new ArrayList<>();
        List<ReActAgent> agents = new ArrayList<>();
        for (int index = 0; index < agentCount; index++) {
            codes.add(uniqueCode("CONCURRENT"));
            agents.add(createConcurrentMemoryAgent("concurrent-isolation-agent-" + index));
        }

        List<Callable<ConversationReplies>> calls = new ArrayList<>();
        for (int index = 0; index < agentCount; index++) {
            ReActAgent agent = agents.get(index);
            String code = codes.get(index);
            calls.add(() -> {
                String writeReply = assertTextWithin(agent,
                        "Remember that my project code is " + code + ".");
                String readReply = assertTextWithin(agent, PROJECT_CODE_QUESTION);
                return new ConversationReplies(writeReply, readReply);
            });
        }

        List<ConversationReplies> replies = runConcurrently(calls, Duration.ofSeconds(120));
        for (int index = 0; index < agentCount; index++) {
            String ownCode = codes.get(index);
            ConversationReplies agentReplies = replies.get(index);
            assertEquals("SAVED=" + ownCode, agentReplies.writeReply().trim(),
                    () -> "Unexpected concurrent write reply: " + agentReplies.writeReply());
            assertEquals("CODE=" + ownCode, agentReplies.readReply().trim(),
                    () -> "Unexpected concurrent read reply: " + agentReplies.readReply());
            for (String otherCode : codes) {
                if (!otherCode.equals(ownCode)) {
                    assertFalse(agentReplies.writeReply().contains(otherCode),
                            () -> "Concurrent write reply leaked another code: "
                                    + agentReplies.writeReply());
                    assertFalse(agentReplies.readReply().contains(otherCode),
                            () -> "Concurrent read reply leaked another code: "
                                    + agentReplies.readReply());
                }
            }
        }
    }

    @Test
    @Timeout(60)
    void shouldForgetContextAfterPublicSessionReset() {
        String code = uniqueCode("ORBIT");
        String replacementCode = uniqueCode("NOVA");
        String userId = "reset-user-" + UUID.randomUUID();
        RuntimeContext originalSession = RuntimeContext.builder()
                .userId(userId)
                .sessionId("reset-before-" + UUID.randomUUID())
                .build();
        RuntimeContext resetSession = RuntimeContext.builder()
                .userId(userId)
                .sessionId("reset-after-" + UUID.randomUUID())
                .build();
        ReActAgent agent = createMemoryAgent("session-reset-agent");

        assertText(agent, originalSession, "Remember that my project code is " + code + ".");
        String beforeReset = assertText(agent, originalSession, PROJECT_CODE_QUESTION);
        assertEquals("CODE=" + code, beforeReset.trim(),
                () -> "Precondition failed; code was not remembered: " + beforeReset);

        // RuntimeContext exposes the public user/session boundary. Switching the session is the
        // supported reset-equivalent operation without inspecting or mutating Memory internals.
        String afterReset = assertText(agent, resetSession, PROJECT_CODE_QUESTION);

        assertEquals("UNKNOWN", afterReset.trim(),
                () -> "Reset session unexpectedly retained a code: " + afterReset);
        assertFalse(afterReset.contains(code),
                () -> "Old project code leaked into the reset session: " + afterReset);

        assertText(agent, resetSession, "Remember that my project code is " + replacementCode + ".");
        String recalledAfterReset = assertText(agent, resetSession, PROJECT_CODE_QUESTION);
        assertEquals("CODE=" + replacementCode, recalledAfterReset.trim(),
                () -> "Reset session did not retain its new code: " + recalledAfterReset);
        assertFalse(recalledAfterReset.contains(code),
                () -> "Reset session leaked the old code after writing a new one: " + recalledAfterReset);
    }

    @Test
    @Timeout(60)
    void shouldUseLatestCorrectionInConversationOrder() {
        String oldCode = uniqueCode("ORBIT");
        String newCode = uniqueCode("NOVA");
        ReActAgent agent = createMemoryAgent("ordering-agent");

        assertText(agent, "Remember that my project code is " + oldCode + ".");
        assertText(agent, "The previous code is obsolete. My new project code is "
                + newCode + ".");
        String recalled = assertText(agent, PROJECT_CODE_QUESTION);

        assertEquals("CODE=" + newCode, recalled.trim(),
                () -> "Agent did not use the latest correction: " + recalled);
        assertFalse(recalled.contains(oldCode),
                () -> "Agent returned the obsolete project code: " + recalled);
    }

    @Test
    @Timeout(60)
    void shouldRetainFactAcrossUnrelatedConversationTurn() {
        String code = uniqueCode("ORBIT");
        ReActAgent agent = createMemoryAgent("intervening-turn-agent");

        assertText(agent, "Remember that my project code is " + code + ".");
        String unrelatedReply = assertText(agent, "Reply only PING.");
        assertEquals("PING", unrelatedReply.trim(),
                () -> "Intervening turn did not complete as requested: " + unrelatedReply);

        String recalled = assertText(agent, PROJECT_CODE_QUESTION);

        assertEquals("CODE=" + code, recalled.trim(),
                () -> "Agent lost the code after an unrelated turn: " + recalled);
        assertFalse(recalled.contains("UNKNOWN"),
                () -> "Agent forgot the code after an unrelated turn: " + recalled);
    }

    private ReActAgent createMemoryAgent(String name) {
        return createMemoryAgent(name, MEMORY_PROMPT);
    }

    private ReActAgent createConcurrentMemoryAgent(String name) {
        return createMemoryAgent(name, CONCURRENT_MEMORY_PROMPT);
    }

    private ReActAgent createMemoryAgent(String name, String prompt) {
        return ReActAgent.builder()
                .name(name)
                .sysPrompt(prompt)
                .model(MODEL_ID)
                .generateOptions(GenerateOptions.builder()
                        .temperature(0.0)
                        .maxTokens(256)
                        .additionalBodyParam("think", false)
                        .build())
                .build();
    }

    private String assertText(ReActAgent agent, String input) {
        Msg result = agent.call(List.of(new UserMessage(input))).block();
        return assertText(result);
    }

    private String assertTextWithin(ReActAgent agent, String input) {
        Msg result = agent.call(List.of(new UserMessage(input))).block(CALL_TIMEOUT);
        return assertText(result);
    }

    private String assertText(ReActAgent agent, RuntimeContext context, String input) {
        Msg result = agent.call(List.of(new UserMessage(input)), context).block(CALL_TIMEOUT);
        return assertText(result);
    }

    private String assertText(Msg result) {
        assertNotNull(result, "agent call must emit a result");
        String text = result.getTextContent();
        assertNotNull(text, "agent result must contain text");
        assertFalse(text.isBlank(), "agent result text must not be blank");
        return text;
    }

    private String uniqueCode(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    private <T> List<T> runConcurrently(List<? extends Callable<T>> calls, Duration timeout)
            throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(calls.size());
        List<Future<T>> futures = List.of();
        try {
            futures = executor.invokeAll(calls, timeout.toMillis(), TimeUnit.MILLISECONDS);
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                assertFalse(future.isCancelled(), "concurrent agent call timed out");
                results.add(future.get());
            }
            return results;
        } finally {
            for (Future<T> future : futures) {
                future.cancel(true);
            }
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS),
                    "concurrent agent tasks did not terminate");
        }
    }

    record ConversationReplies(String writeReply, String readReply) {
    }
}
