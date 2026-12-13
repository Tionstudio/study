package ru.tionstudio.ai.advent.challenge.agent.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.tionstudio.ai.advent.challenge.llm.LlmClient;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Deterministic last-mile egress guard for cloud LLM requests. */
public final class PrivacyGuard {
    public record Match(String category, String masked) { }
    public record Inspection(boolean privateData, List<Match> matches) {
        public boolean allowed() { return !privateData; }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_MATCHES = 30;
    private static final Map<String, Pattern> RULES = new LinkedHashMap<>();
    static {
        RULES.put("Явная метка конфиденциальности", Pattern.compile(
                "(?iu)\\b(?:приватн\\w*|конфиденциальн\\w*|секретн\\w*|личн(?:ые|ых|ым) данн\\w*|private|confidential)\\b"));
        RULES.put("Email", Pattern.compile("(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b"));
        RULES.put("Телефон", Pattern.compile("(?<!\\w)(?:\\+?7|8)[\\s()\\-]*\\d{3}[\\s()\\-]*\\d{3}[\\s\\-]*\\d{2}[\\s\\-]*\\d{2}(?!\\w)"));
        RULES.put("IP-адрес", Pattern.compile("(?<!\\d)(?:\\d{1,3}\\.){3}\\d{1,3}(?!\\d)"));
        RULES.put("Банковская карта", Pattern.compile("(?<!\\d)(?:\\d[ -]*?){13,19}(?!\\d)"));
        RULES.put("Паспорт / СНИЛС / ИНН", Pattern.compile(
                "(?iu)(?:паспорт|снилс|инн|серия\\s+и\\s+номер)[^\\n\\r]{0,50}\\d"));
        RULES.put("Пароль / токен / ключ", Pattern.compile(
                "(?iu)(?:парол\\w*|password|passwd|api[_ -]?key|access[_ -]?token|secret|bearer)\\s*[:=]\\s*[^\\s,;]+"));
        RULES.put("Формат секретного ключа", Pattern.compile(
                "\\b(?:sk-[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9]{20,}|AKIA[A-Z0-9]{16})\\b"));
    }

    private PrivacyGuard() { }

    public static Inspection inspect(List<LlmClient.Message> messages) {
        List<Match> matches = new ArrayList<>();
        for (LlmClient.Message message : messages) {
            String content = message == null ? "" : message.content();
            if (content == null) continue;
            for (Map.Entry<String, Pattern> rule : RULES.entrySet()) {
                Matcher matcher = rule.getValue().matcher(content);
                while (matcher.find() && matches.size() < MAX_MATCHES) {
                    matches.add(new Match(rule.getKey(), mask(matcher.group())));
                }
            }
        }
        return new Inspection(!matches.isEmpty(), List.copyOf(matches));
    }

    public static ObjectNode blockedEvent(Inspection inspection, String stage, String model) {
        ObjectNode event = MAPPER.createObjectNode();
        event.put("time", Instant.now().toString());
        event.put("stage", stage);
        event.put("cloudModel", model);
        ArrayNode items = event.putArray("matches");
        for (Match match : inspection.matches()) {
            items.addObject().put("category", match.category()).put("masked", match.masked());
        }
        return event;
    }

    private static String mask(String value) {
        String compact = value.replaceAll("\\s+", " ").trim();
        if (compact.length() <= 4) return "••••";
        return compact.substring(0, Math.min(3, compact.length())) + "••••"
                + compact.substring(Math.max(compact.length() - 2, 3));
    }
}
