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
    ABORTED,

    /** Created while the device was offline: the server will send it when the device reconnects (ADR 0016). */
    QUEUED,

    /** The device did not receive it before its expiry; the server stopped sending it (ADR 0016). */
    EXPIRED;

    companion object {
        fun fromString(value: String): TaskState =
            entries.find { it.name == value } ?: UNDEFINED

        /**
         * States that end a task: the device reports nothing after them
         * (croniot-iot `Tasks/TaskLifecycle.h`), so the server and the app treat
         * them as the task's final result. EXPIRED is the server's own: a state the
         * device reports later still wins over it (the device is the truth).
         */
        val TERMINAL: Set<TaskState> = setOf(COMPLETED, ERROR, ABORTED, EXPIRED)

        fun isTerminal(state: String): Boolean = fromString(state) in TERMINAL
    }
}
