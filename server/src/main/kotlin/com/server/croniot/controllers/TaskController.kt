package com.server.croniot.controllers

import com.server.croniot.application.ApplicationScope
import com.server.croniot.application.DomainException
import com.server.croniot.data.mappers.toDto
import com.server.croniot.data.repositories.TaskRepository
import com.server.croniot.mqtt.MqttController
import com.server.croniot.services.DeviceService
import com.server.croniot.services.TaskService
import com.server.croniot.services.TaskTypeService
import croniot.measure
import croniot.messages.MessageAddTask
import croniot.messages.MessageFactory
import croniot.messages.MessageRequestTaskStateInfoSync
import croniot.models.TaskProgressUpdate
import croniot.models.TaskState
import croniot.models.TaskStateInfo
import croniot.models.errors.DomainError
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import javax.inject.Inject

class TaskController @Inject constructor(
    private val taskService: TaskService,
    private val taskTypeService: TaskTypeService,
    private val deviceService: DeviceService,
    private val tasksRepository: TaskRepository,
    private val applicationScope: ApplicationScope,
) {

    private val logger = KotlinLogging.logger {}

    /**
     * A state reported by the device: over MQTT (`/iot_to_server/task_progress_update/<uuid>`) or,
     * for terminal states, also as a durable `task_final` event from the journal
     * ([com.server.croniot.services.TaskEventTracker], [fromJournal] = true).
     */
    fun addTaskProgress(deviceUuid: String, taskProgressUpdate: TaskProgressUpdate, fromJournal: Boolean = false) {
        try {
            measure("messageArrived processing", log = { logger.debug { it } }) {
                val t0 = System.currentTimeMillis()

                // println("TIME: $t0.")

                val taskUid = taskProgressUpdate.taskUid ?: return
                val taskTypeUid = taskProgressUpdate.taskTypeUid
                val taskProgress = taskProgressUpdate.progress
                val taskState = taskProgressUpdate.state
                val errorMessage = taskProgressUpdate.errorMessage

                val device = deviceService.getByUuid(deviceUuid) ?: return
                // if (!taskTypeService.exists(device.uuid, taskTypeUid)) return

                val deviceId = deviceService.getId(deviceUuid) ?: return
                taskTypeService.getId(deviceId, taskTypeUid) ?: return
                val sentAt = taskService.iotSendTimestamps.remove("$deviceUuid:$taskTypeUid")
                // if (sentAt != null) {
                // println("[RTT] IoT round-trip (server→IoT→server): ${t0 - sentAt}ms (state=$taskState)")
                // }
                // println("[RTT] addTaskProgress DB lookups: ${System.currentTimeMillis() - t0}ms (state=$taskState, taskUid=$taskUid)")

                val existingTask = tasksRepository.get(deviceUuid, taskTypeUid, taskUid)

                if (existingTask == null) {
                    // No task is ever created here (it used to, and left ghost tasks behind): the
                    // only tasks are the ones the app creates. What arrives without one is the
                    // answer to a state sync (taskUid -1), an order that came over BLE (0) or a
                    // task the server does not know; the app still gets it live, for the current
                    // state of a switch, but nothing is stored. The journal copy of a terminal
                    // state is old news by then and is dropped.
                    if (fromJournal) {
                        logger.debug { "task_final for unknown task $taskUid (type $taskTypeUid) of $deviceUuid, ignored" }
                    } else {
                        forwardUntrackedState(deviceUuid, taskTypeUid, taskUid, taskState, taskProgress, errorMessage)
                    }
                    return@measure
                }

                measure("existingTask processing", log = { logger.debug { it } }) {
                    handleExistingTask(
                        deviceUuid,
                        taskTypeUid,
                        taskUid,
                        taskState,
                        taskProgress,
                        errorMessage
                    )
                }
                // println("[RTT] addTaskProgress TOTAL: ${System.currentTimeMillis() - t0}ms (state=$taskState)")
            }
        } catch (e: Exception) {
            logger.error(e) { "Error processing task progress for device $deviceUuid" }
        }
    }

    private fun forwardUntrackedState(
        deviceUuid: String,
        taskTypeUid: Long,
        taskUid: Long,
        taskState: String,
        taskProgress: Double,
        errorMessage: String,
    ) {
        if (taskUid > 0) {
            logger.warn { "State $taskState for unknown task $taskUid (type $taskTypeUid) of $deviceUuid: forwarded, not stored" }
        }
        val stateInfoDto = TaskStateInfo(taskUid, ZonedDateTime.now(), taskState, taskProgress, errorMessage).toDto()
        applicationScope.launch {
            MqttController.sendNewTaskStateInfo(deviceUuid, taskTypeUid, taskUid, stateInfoDto)
        }
    }

    private fun handleExistingTask(
        deviceUuid: String,
        taskTypeUid: Long,
        taskUid: Long,
        taskState: String,
        taskProgress: Double,
        errorMessage: String,
    ) {
        val t0 = System.currentTimeMillis()
        val task = tasksRepository.get(deviceUuid, taskTypeUid, taskUid) ?: return
        val taskId = tasksRepository.getId(deviceUuid, taskTypeUid, taskUid) ?: return
        logger.debug { "handleExistingTask get: ${System.currentTimeMillis() - t0}ms" }

        // Any state from the device means it has the task: out of the delivery queue (ADR 0016).
        tasksRepository.markDelivered(taskId)

        // A terminal state is final. This also drops the second copy of a terminal state, which
        // arrives both by MQTT and by the journal (task_final), in whichever order. EXPIRED is
        // the server's guess, not the device's: if the device did get the task, its state wins.
        val latestState = tasksRepository.getLatestState(taskId)
        if (latestState != null && TaskState.isTerminal(latestState) && latestState != TaskState.EXPIRED.name) {
            logger.debug { "Task $taskUid (type $taskTypeUid) of $deviceUuid already ended in $latestState, ignoring $taskState" }
            return
        }

        val stateInfo = TaskStateInfo(
            task.uid,
            ZonedDateTime.now(),
            taskState,
            taskProgress,
            errorMessage,
        )
        taskService.createTaskState(stateInfo, taskId)
        logger.debug { "handleExistingTask createState: ${System.currentTimeMillis() - t0}ms" }

        val stateInfoDto = stateInfo.toDto()
        applicationScope.launch {
            MqttController.sendNewTaskStateInfo(deviceUuid, taskTypeUid, taskUid, stateInfoDto)
            logger.debug { "handleExistingTask MQTT sent: ${System.currentTimeMillis() - t0}ms (state=$taskState)" }
        }
    }

    suspend fun addTask(call: ApplicationCall) {
        val message = call.receiveText()
        val messageAddTask = MessageFactory.fromJson<MessageAddTask>(message)
        val result = taskService.addTask(messageAddTask)
        call.respond(result)
    }

    suspend fun getTaskConfigurations(call: ApplicationCall) {
        val deviceUuid = call.parameters["deviceUuid"]
            ?: throw DomainException(DomainError.Validation("deviceUuid", "Missing deviceUuid"))

        val taskConfigurations = taskService.getTasksByDeviceUuid(deviceUuid)

        if (taskConfigurations.isNotEmpty()) {
            call.respond(taskConfigurations)
        } else {
            throw DomainException(DomainError.NotFound("task configurations for $deviceUuid"))
        }
    }

    suspend fun getTaskStateInfoHistory(call: ApplicationCall) {
        val deviceUuid = call.parameters["deviceUuid"]
            ?: throw DomainException(DomainError.Validation("deviceUuid", "Missing deviceUuid"))

        val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
        val before = parseBefore(call.request.queryParameters["before"])
        val beforeId = call.request.queryParameters["beforeId"]?.toLongOrNull()
        val taskTypeUid = call.request.queryParameters["taskTypeUid"]?.toLongOrNull()

        val history = taskService.getTaskStateInfoHistory(deviceUuid, limit, before, beforeId, taskTypeUid)
        call.respond(history)
    }

    suspend fun getTaskStateInfoHistoryCount(call: ApplicationCall) {
        val deviceUuid = call.parameters["deviceUuid"]
            ?: throw DomainException(DomainError.Validation("deviceUuid", "Missing deviceUuid"))

        val before = parseBefore(call.request.queryParameters["before"])
        val beforeId = call.request.queryParameters["beforeId"]?.toLongOrNull()
        val taskTypeUid = call.request.queryParameters["taskTypeUid"]?.toLongOrNull()
        val total = taskService.getTaskStateInfoHistoryCount(deviceUuid, before, beforeId, taskTypeUid)
        call.respond(total)
    }

    suspend fun requestTaskStateInfoSync(call: ApplicationCall) {
        val message = call.receiveText()
        val messageAddTask = MessageFactory.fromJson<MessageRequestTaskStateInfoSync>(message)

        val result = taskService.requestTaskStateInfoSync(
            messageAddTask.deviceUuid,
            messageAddTask.taskTypeUid.toLong(),
        )
        call.respond(result)
    }

    private fun parseBefore(raw: String?): java.time.OffsetDateTime? {
        if (raw == null) return null
        return raw.toLongOrNull()?.let {
            java.time.Instant.ofEpochMilli(it).atOffset(java.time.ZoneOffset.UTC)
        } ?: runCatching {
            java.time.OffsetDateTime.parse(raw)
        }.getOrNull()
    }
}
