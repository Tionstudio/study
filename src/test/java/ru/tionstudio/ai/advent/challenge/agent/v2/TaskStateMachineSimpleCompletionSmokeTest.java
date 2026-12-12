package ru.tionstudio.ai.advent.challenge.agent.v2;

import com.fasterxml.jackson.databind.node.ObjectNode;

/** Direct completion is limited to one simple, actively executing step. */
public class TaskStateMachineSimpleCompletionSmokeTest {
    public static void main(String[] args) {
        ObjectNode state = simpleTask();
        int revision = state.path("revision").asInt();
        TaskStateMachine.SimpleCompletion completed =
                TaskStateMachine.completeSimpleSingleStep(state, "Париж");
        assertValue(completed.completed(), "simple step completes");
        assertValue("done".equals(completed.state().path("stage").asText()), "task is done");
        assertValue("done".equals(completed.state().path("plan").get(0).path("status").asText()),
                "step is done");
        assertValue("Париж".equals(completed.state().path("plan").get(0).path("result").asText()),
                "answer becomes step result");
        assertValue("not_required".equals(completed.state().path("validationStatus").asText()),
                "separate validation is skipped");
        assertValue(completed.state().path("revision").asInt() == revision + 1, "revision increments");
        assertValue("execution".equals(state.path("stage").asText()), "source remains unchanged");

        ObjectNode needsInput = simpleTask();
        ((ObjectNode) needsInput.path("plan").get(0)).put("requiresUserInput", true);
        assertRejected(needsInput, "Ответ", "user input");

        ObjectNode multipleSteps = simpleTask();
        ObjectNode second = (ObjectNode) multipleSteps.path("plan").get(0).deepCopy();
        second.put("status", "pending");
        multipleSteps.withArray("plan").add(second);
        assertRejected(multipleSteps, "Ответ", "multiple steps");

        ObjectNode wrongStage = simpleTask();
        wrongStage.put("stage", "planning");
        assertRejected(wrongStage, "Ответ", "wrong stage");

        assertRejected(simpleTask(), "  ", "blank answer");
        System.out.println("TaskStateMachineSimpleCompletionSmokeTest: OK");
    }

    private static ObjectNode simpleTask() {
        ObjectNode state = TaskStateMachine.newTask("Назови столицу Франции", null);
        state.put("stage", "execution");
        state.put("planStatus", "approved");
        ObjectNode step = state.withArray("plan").addObject();
        step.put("title", "Ответить на вопрос");
        step.put("status", "in_progress");
        step.put("requiresUserInput", false);
        step.put("requiredForValidation", true);
        return state;
    }

    private static void assertRejected(ObjectNode state, String answer, String label) {
        TaskStateMachine.SimpleCompletion result = TaskStateMachine.completeSimpleSingleStep(state, answer);
        assertValue(!result.completed() && result.state() == null && !result.reason().isBlank(), label);
    }

    private static void assertValue(boolean condition, String label) {
        if (!condition) throw new AssertionError("Failed: " + label);
    }
}
