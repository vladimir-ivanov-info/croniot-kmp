package com.server.croniot.services

import com.server.croniot.controllers.TaskController
import com.server.croniot.mqtt.DeviceLogRecord
import com.server.croniot.ota.OtaEvents
import croniot.models.TaskProgressUpdate
import croniot.models.TaskState
import io.github.oshai.kotlinlogging.KotlinLogging
import javax.inject.Inject

// The durable path of a task's terminal state. The device publishes every
// state over MQTT (QoS 2, but only kept in esp-mqtt's RAM outbox), and a
// terminal one (COMPLETED, ERROR, ABORTED) also as a `task_final` event in
// its journal, which the Uplink resends until the server acks it
// (croniot-iot Tasks/TaskController.cpp, recordFinalState). If the MQTT
// copy was lost, this one ends the task; if both arrive, TaskController
// keeps the first because a terminal state is final.
// Called with newly inserted events only: a resent batch changes nothing.
class TaskEventTracker @Inject constructor(
    private val taskController: TaskController,
) {
    private val logger = KotlinLogging.logger {}

    fun onEvents(deviceUuid: String, records: List<DeviceLogRecord>) {
        for (record in records.sortedBy { it.seq }) {
            if (record.tag != FINAL_STATE_EVENT) continue
            // One bad record must not cost the others (or the batch's ack).
            runCatching {
                val update = parse(record.message)
                if (update == null) {
                    logger.warn { "device $deviceUuid: unreadable $FINAL_STATE_EVENT event: ${record.message}" }
                } else {
                    taskController.addTaskProgress(deviceUuid, update, fromJournal = true)
                }
            }.onFailure { logger.warn(it) { "device $deviceUuid: could not apply $FINAL_STATE_EVENT" } }
        }
    }

    companion object {
        /** croniot-iot `Tasks/TaskLifecycle.h` kFinalStateEvent. */
        const val FINAL_STATE_EVENT = "task_final"

        /** `taskTypeUid=1 taskUid=42 state=ERROR error=<free text, last>` → the update, or null. */
        fun parse(message: String): TaskProgressUpdate? {
            // Same `key=value` rendering as the OTA events (croniot::log::event()).
            val fields = OtaEvents.parseFields(message)
            val taskTypeUid = fields["taskTypeUid"]?.toLongOrNull() ?: return null
            val taskUid = fields["taskUid"]?.toLongOrNull() ?: return null
            val state = fields["state"]?.takeIf { TaskState.isTerminal(it) } ?: return null
            return TaskProgressUpdate(
                taskTypeUid = taskTypeUid,
                taskUid = taskUid,
                state = state,
                progress = if (state == TaskState.COMPLETED.name) 100.0 else 0.0,
                errorMessage = fields["error"].orEmpty(),
            )
        }
    }
}
