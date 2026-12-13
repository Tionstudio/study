package ru.tionstudio.ai.advent.challenge.agent.v2;

import ru.tionstudio.ai.advent.challenge.llm.LlmClient;

import java.util.List;

public class PrivacyGuardSmokeTest {
    public static void main(String[] args) {
        PrivacyGuard.Inspection clean = PrivacyGuard.inspect(List.of(
                new LlmClient.Message("user", "Сравни публичные планы тарифов.")));
        require(clean.allowed(), "Public request must be allowed");

        PrivacyGuard.Inspection email = PrivacyGuard.inspect(List.of(
                new LlmClient.Message("user", "Напиши alexander@example.com об отчёте.")));
        require(email.privateData(), "Email must be blocked");
        require(!PrivacyGuard.blockedEvent(email, "chat", "kimi").toString().contains("alexander@example.com"),
                "Panel event must not contain the raw email");

        PrivacyGuard.Inspection secret = PrivacyGuard.inspect(List.of(
                new LlmClient.Message("user", "API_KEY=sk-1234567890abcdef1234")));
        require(secret.privateData(), "API key must be blocked");

        PrivacyGuard.Inspection rag = PrivacyGuard.inspect(List.of(
                new LlmClient.Message("user", "Обобщи документ"),
                new LlmClient.Message("tool", "Конфиденциально: паспорт 4512 345678")));
        require(rag.privateData(), "Private RAG/tool context must be blocked even with a public question");

        PrivacyGuard.Inspection history = PrivacyGuard.inspect(List.of(
                new LlmClient.Message("user", "Телефон +7 916 123-45-67"),
                new LlmClient.Message("assistant", "Принято"),
                new LlmClient.Message("user", "Продолжи")));
        require(history.privateData(), "Private earlier history must block later cloud fallback");
        System.out.println("PrivacyGuardSmokeTest OK");
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
