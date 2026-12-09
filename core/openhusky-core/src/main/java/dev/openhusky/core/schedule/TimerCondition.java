package dev.openhusky.core.schedule;

import java.util.Objects;

/**
 * Optional early-cancellation condition attached to a one-shot timer (RFC-018 §3.3).
 */
public sealed interface TimerCondition permits
        TimerCondition.None,
        TimerCondition.OnAnyInject,
        TimerCondition.OnTaskCompleted {

    String TYPE_NONE = "NONE";
    String TYPE_ON_ANY_INJECT = "ON_ANY_INJECT";
    String TYPE_ON_TASK_COMPLETED = "ON_TASK_COMPLETED";

    String type();

    default String target() {
        return null;
    }

    static TimerCondition none() {
        return None.INSTANCE;
    }

    static TimerCondition onAnyInject() {
        return OnAnyInject.INSTANCE;
    }

    static TimerCondition onTaskCompleted(String taskId) {
        return new OnTaskCompleted(taskId);
    }

    static TimerCondition fromParts(String type, String target) {
        if (type == null || type.isBlank() || TYPE_NONE.equalsIgnoreCase(type.trim())) {
            return None.INSTANCE;
        }
        if (TYPE_ON_ANY_INJECT.equalsIgnoreCase(type.trim())) {
            return OnAnyInject.INSTANCE;
        }
        if (TYPE_ON_TASK_COMPLETED.equalsIgnoreCase(type.trim())) {
            return new OnTaskCompleted(target);
        }
        throw new IllegalArgumentException("Unsupported TimerCondition type: " + type);
    }

    record None() implements TimerCondition {
        static final None INSTANCE = new None();

        @Override
        public String type() {
            return TYPE_NONE;
        }
    }

    record OnAnyInject() implements TimerCondition {
        static final OnAnyInject INSTANCE = new OnAnyInject();

        @Override
        public String type() {
            return TYPE_ON_ANY_INJECT;
        }
    }

    record OnTaskCompleted(String taskId) implements TimerCondition {
        public OnTaskCompleted {
            if (taskId == null || taskId.isBlank()) {
                throw new IllegalArgumentException("taskId must not be blank for ON_TASK_COMPLETED");
            }
            taskId = taskId.trim();
        }

        @Override
        public String type() {
            return TYPE_ON_TASK_COMPLETED;
        }

        @Override
        public String target() {
            return taskId;
        }
    }
}
