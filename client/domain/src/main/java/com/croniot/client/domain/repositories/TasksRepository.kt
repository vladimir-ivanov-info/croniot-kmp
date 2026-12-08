package com.croniot.client.domain.repositories

import Outcome
import com.croniot.client.domain.errors.TaskError
import com.croniot.client.domain.models.Task
import com.croniot.client.domain.models.TaskDelivery
import com.croniot.client.domain.models.TaskStateInfo
import com.croniot.client.domain.models.TaskStateInfoHistoryEntry
import com.croniot.client.domain.models.events.TaskStateInfoEvent
import kotlinx.coroutines.flow.Flow

interface TasksRepository {

    fun getLatestTaskStateInfo(deviceUuid: String, taskTypeUid: Long): TaskStateInfo?

    fun getLatestTaskUidForTaskType(deviceUuid: String, taskTypeUid: Long): Long?

    fun getLatestTaskStateInfoEmittedByIoT(deviceUuid: String, taskTypeUid: Long): TaskStateInfo?

    suspend fun fetchTasks(deviceUuid: String): Outcome<List<Task>, TaskError>

    suspend fun listenTasks(deviceUuid: String)

    suspend fun listenTaskStateInfos(deviceUuid: String)

    suspend fun stopListeningFor(deviceUuid: String)

    suspend fun stopAllListeners()

    fun observeNewTasks(deviceUuid: String): Flow<Task>

    fun observeTaskStateInfoUpdates(deviceUuid: String): Flow<TaskStateInfoEvent>

    suspend fun sendNewTask(newTask: Task): Outcome<TaskDelivery, TaskError>

    suspend fun addTask(task: Task)

    suspend fun requestTaskStateInfoSync(deviceUuid: String, taskTypeUid: Long): Outcome<Unit, TaskError>

    suspend fun fetchTaskStateInfoHistory(
        deviceUuid: String,
        limit: Int,
        before: String? = null,
        beforeId: Long? = null,
        taskTypeUid: Long? = null,
    ): Outcome<List<TaskStateInfoHistoryEntry>, TaskError>

    suspend fun fetchTaskStateInfoHistoryCount(
        deviceUuid: String,
        before: String? = null,
        beforeId: Long? = null,
        taskTypeUid: Long? = null,
    ): Outcome<Int, TaskError>
}
