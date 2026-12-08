package com.server.croniot.services

import com.server.croniot.application.ApplicationScope
import com.server.croniot.data.db.daos.PendingTask
import com.server.croniot.data.mappers.toDto
import com.server.croniot.data.repositories.DeviceRepository
import com.server.croniot.data.repositories.TaskRepository
import com.server.croniot.data.repositories.TaskTypeRepository
import com.server.croniot.mqtt.MqttController
import croniot.messages.MessageAddTask
import croniot.models.ParameterTask
import croniot.models.Result
import croniot.models.Task
import croniot.models.TaskState
import croniot.models.TaskStateInfo
import croniot.models.dto.TaskDto
import croniot.models.dto.TaskStateInfoHistoryEntryDto
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

class TaskService @Inject constructor(
    private val taskRepository: TaskRepository,
    private val taskTypeRepository: TaskTypeRepository,
    private val deviceRepository: DeviceRepository,
    private val applicationScope: ApplicationScope,
    private val taskDeliveryService: TaskDeliveryService,
) {

    private val logger = KotlinLogging.logger {}

    val iotSendTimestamps = ConcurrentHashMap<String, Long>()

    fun createTaskState(taskStateInfo: TaskStateInfo, taskId: Long) {
        taskRepository.createTaskState(taskStateInfo, taskId)
    }

    fun addTask(message: MessageAddTask): Result {
        try {
            val t0 = System.currentTimeMillis()
            val deviceUuid = message.deviceUuid
            val taskTypeUid = message.taskTypeUid
            val parametersValues = message.parametersValues

            val device = deviceRepository.getLazy(deviceUuid) ?: return Result(false, "")
            val deviceId = deviceRepository.getId(deviceUuid) ?: return Result(false, "")

            val taskTypeExists = taskTypeRepository.exists(
                taskTypeUid = taskTypeUid.toLong(),
                deviceId = deviceId
            )
            if (!taskTypeExists) return Result(false, "")

            val taskTypeId = taskTypeRepository.getId(deviceId = deviceId, taskTypeUid = taskTypeUid.toLong())
                ?: return Result(false, "")

            val parametersValuesForDatabase = mutableMapOf<ParameterTask, String>()
            for ((parameterUid, value) in parametersValues) {
                val parameterTask = taskTypeRepository.getParameterTaskByUid(
                    parameterUid = parameterUid,
                    taskTypeId = taskTypeId
                )
                parameterTask?.let { parametersValuesForDatabase[it] = value }
            }
            val t1 = System.currentTimeMillis()
            logger.debug { "addTask DB lookups: ${t1 - t0}ms" }

            val taskUid = taskRepository.nextUid()
            val task = Task(taskUid, parametersValuesForDatabase, taskTypeUid.toLong())
            // Pending (in the delivery queue) until the device reports a state for it, ADR 0016.
            val taskId = taskRepository.create(task, taskTypeId, taskDeliveryService.expiresAt())
            val t2 = System.currentTimeMillis()
            logger.debug { "addTask create task: ${t2 - t1}ms" }

            // Never claim a delivery that has not happened: with the device offline the task is
            // QUEUED and the response says so.
            val initialState = if (taskDeliveryService.isOnline(deviceId)) TaskState.CREATED else TaskState.QUEUED
            val taskStateInfo = TaskStateInfo(taskUid, ZonedDateTime.now(), initialState.name, 0.0, "")
            taskRepository.createTaskState(taskStateInfo, taskId)
            val t3 = System.currentTimeMillis()
            logger.debug { "addTask createState: ${t3 - t2}ms" }

            val taskWithState = task.copy(mostRecentStateInfo = taskStateInfo)
            applicationScope.launch {
                val tMqtt0 = System.currentTimeMillis()
                MqttController.sendNewTask(deviceUuid, taskWithState)
                val tMqtt1 = System.currentTimeMillis()
                // Even if device_status says offline (it may be stale): the device ignores a repeat.
                taskDeliveryService.send(listOf(PendingTask(taskId, deviceUuid, taskWithState)))
                val tMqtt2 = System.currentTimeMillis()
                iotSendTimestamps["$deviceUuid:$taskTypeUid"] = tMqtt2
                logger.debug {
                    "addTask MQTT sendNewTask(→Android): ${tMqtt1 - tMqtt0}ms, sendTaskToDevice(→IoT): ${tMqtt2 - tMqtt1}ms"
                }
            }
            logger.debug { "addTask TOTAL (before MQTT): ${System.currentTimeMillis() - t0}ms" }

            // The app tells "sent" from "queued" by this message.
            return Result(true, initialState.name)
        } catch (e: Exception) {
            logger.error(e) { "Error in addTask" }
            return Result(false, "")
        }
    }

    fun getTasksByDeviceUuid(deviceUuid: String): List<TaskDto> {
        val tasks = taskRepository.getAll(deviceUuid)
        return tasks.map { it.toDto() }
    }

    fun getTaskStateInfoHistory(
        deviceUuid: String,
        limit: Int,
        before: java.time.OffsetDateTime?,
        beforeId: Long?,
        taskTypeUid: Long? = null,
    ): List<TaskStateInfoHistoryEntryDto> {
        return taskRepository.getAllStateInfoHistory(deviceUuid, limit, before, beforeId, taskTypeUid)
    }

    fun getTaskStateInfoHistoryCount(
        deviceUuid: String,
        before: java.time.OffsetDateTime?,
        beforeId: Long?,
        taskTypeUid: Long? = null,
    ): Int {
        return taskRepository.getAllStateInfoHistoryCount(deviceUuid, before, beforeId, taskTypeUid)
    }

    fun requestTaskStateInfoSync(deviceUuid: String, taskTypeUid: Long): Result {
        // TODO validate device/task type existence
        applicationScope.launch {
            MqttController.requestTaskStateInfoSync(deviceUuid, taskTypeUid)
        }
        return Result(true, "")
    }
}
