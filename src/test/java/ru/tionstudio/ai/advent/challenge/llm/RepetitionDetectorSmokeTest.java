package ru.tionstudio.ai.advent.challenge.llm;

/** Deterministic checks for alternating and punctuation-free model loops. */
public class RepetitionDetectorSmokeTest {
    public static void main(String[] args) {
        RepetitionDetector alternating = new RepetitionDetector(5);
        RepetitionDetector.Detection detected = null;
        for (int i = 0; i < 8 && detected == null; i++) {
            detected = alternating.accept("Wait, I'll do list_files and read_file for AgentProtocol.java.\n");
            if (detected == null) detected = alternating.accept("Let's do it. Okay, I'll output the JSON now.\n");
        }
        assertValue(detected != null, "alternating example");

        RepetitionDetector normal = new RepetitionDetector(5);
        for (String line : new String[]{"Первый пункт содержит самостоятельное объяснение.\n",
                "Второй пункт описывает другой результат проверки.\n",
                "Третий пункт завершает обычный полезный ответ.\n"}) {
            assertValue(normal.accept(line) == null, "ordinary answer must pass");
        }
        assertValue(normal.finish() == null, "ordinary answer at finish");

        RepetitionDetector periodic = new RepetitionDetector(5);
        String block = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
        detected = null;
        for (int i = 0; i < 3 && detected == null; i++) detected = periodic.accept(block);
        assertValue(detected != null, "three periodic blocks without punctuation");
        System.out.println("RepetitionDetectorSmokeTest: OK");
    }

    private static void assertValue(boolean condition, String label) {
        if (!condition) throw new AssertionError("Failed: " + label);
    }
}
