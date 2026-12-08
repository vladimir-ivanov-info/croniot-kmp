package croniot.models

enum class TaskState {
    UNDEFINED,
    CREATED,
    RECEIVED,
    STORED_LOCALLY_IN_DESTINATION,
    RUNNING,
    COMPLETED,
    ERROR,
    PAUSED,
    ACCESSED_BY_DESTINATION,

    /** The device restarted while the task was running; reported by the device on its next boot. */
    ABORTED;

    companion object {
        fun fromString(value: String): TaskState =
            entries.find { it.name == value } ?: UNDEFINED

        /**
         * States that end a task: the device reports nothing after them
         * (croniot-iot `Tasks/TaskLifecycle.h`), so the server and the app treat
         * them as the task's final result.
         */
        val TERMINAL: Set<TaskState> = setOf(COMPLETED, ERROR, ABORTED)

        fun isTerminal(state: String): Boolean = fromString(state) in TERMINAL
    }
}
