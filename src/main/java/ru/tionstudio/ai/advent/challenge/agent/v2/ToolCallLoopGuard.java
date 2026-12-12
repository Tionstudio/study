package ru.tionstudio.ai.advent.challenge.agent.v2;

import ru.tionstudio.ai.advent.challenge.agent.AgentProtocol;
import ru.tionstudio.ai.advent.challenge.agent.AgentTools;

import java.util.HashMap;
import java.util.Map;

/** Per-turn guard against repeating exactly the same tool call without progress. */
public final class ToolCallLoopGuard {
    public record Decision(boolean allowed, AgentTools.ToolResult blockedResult,
                           String signature, int repetitions) { }

    private final Map<String, Integer> counts = new HashMap<>();
    private final Map<String, AgentTools.ToolResult> completed = new HashMap<>();

    /** Reserves a call atomically: parallel calls in one batch cannot bypass the limit. */
    public synchronized Decision before(AgentProtocol.ToolCall call) {
        String signature = signature(call);
        int count = counts.merge(signature, 1, Integer::sum);
        if (count <= 2) return new Decision(true, null, signature, count);
        AgentTools.ToolResult previous = completed.get(signature);
        String previousResult = previous == null ? "Результат предыдущего вызова доступен выше в контексте."
                : "Предыдущий результат (" + (previous.ok() ? "успех" : "ошибка") + "): "
                        + abbreviate(previous.text());
        return new Decision(false, new AgentTools.ToolResult(false,
                "Повторный вызов заблокирован: та же команда с теми же аргументами уже выполнялась "
                        + (count - 1) + " раз(а). НЕ повторяй её. " + previousResult
                        + " Используй этот результат и переходи к следующему шагу или дай финальный ответ."),
                signature, count);
    }

    public synchronized void after(String signature, AgentTools.ToolResult result) {
        if (result != null) completed.put(signature, result);
    }

    public synchronized void reset() {
        counts.clear();
        completed.clear();
    }

    public static String signature(AgentProtocol.ToolCall call) {
        return call.tool() + ":" + call.args().toString();
    }

    private static String abbreviate(String text) {
        if (text == null) return "";
        return text.length() <= 3000 ? text : text.substring(0, 3000) + "…";
    }
}
