package ru.tionstudio.ai.advent.challenge.llm;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Incremental detector for alternating sentences and periodic text loops. */
public final class RepetitionDetector {
    public record Detection(String unit, int repetitions) { }

    private final int frequencyLimit;
    private final StringBuilder pending = new StringBuilder();
    private final StringBuilder recent = new StringBuilder();
    private final Map<String, Integer> frequencies = new HashMap<>();
    private int sincePeriodicCheck;

    public RepetitionDetector(int frequencyLimit) {
        this.frequencyLimit = Math.max(3, frequencyLimit);
    }

    /** Returns a detection once; further input after a detection is ignored. */
    public Detection accept(String fragment) {
        if (fragment == null || fragment.isEmpty()) return null;
        pending.append(fragment);
        recent.append(fragment);
        if (recent.length() > 16_000) recent.delete(0, recent.length() - 12_000);
        sincePeriodicCheck += fragment.length();
        Detection detected = consumeCompleteUnits();
        if (detected != null) return detected;
        if (sincePeriodicCheck >= 128) {
            sincePeriodicCheck = 0;
            return periodicSuffix();
        }
        return null;
    }

    public Detection finish() {
        Detection detected = consumeUnit(pending.toString());
        pending.setLength(0);
        return detected != null ? detected : periodicSuffix();
    }

    private Detection consumeCompleteUnits() {
        int start = 0;
        for (int i = 0; i < pending.length(); i++) {
            char c = pending.charAt(i);
            if (c == '\n' || c == '.' || c == '!' || c == '?') {
                Detection detected = consumeUnit(pending.substring(start, i + 1));
                if (detected != null) return detected;
                start = i + 1;
            }
        }
        if (start > 0) pending.delete(0, start);
        if (pending.length() > 4000) pending.delete(0, pending.length() - 2000);
        return null;
    }

    private Detection consumeUnit(String raw) {
        String unit = normalize(raw);
        if (unit.length() < 20) return null;
        int count = frequencies.merge(unit, 1, Integer::sum);
        if (count >= frequencyLimit) return new Detection(abbreviate(unit), count);
        return null;
    }

    /** Detects three identical adjacent blocks even without punctuation/newlines. */
    private Detection periodicSuffix() {
        String text = normalize(recent.toString());
        int maxBlock = Math.min(1000, text.length() / 3);
        for (int size = 40; size <= maxBlock; size++) {
            String third = text.substring(text.length() - size);
            String second = text.substring(text.length() - size * 2, text.length() - size);
            String first = text.substring(text.length() - size * 3, text.length() - size * 2);
            if (third.equals(second) && third.equals(first)) return new Detection(abbreviate(third), 3);
        }
        return null;
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    private static String abbreviate(String text) {
        return text.length() <= 160 ? text : text.substring(0, 160) + "…";
    }
}
