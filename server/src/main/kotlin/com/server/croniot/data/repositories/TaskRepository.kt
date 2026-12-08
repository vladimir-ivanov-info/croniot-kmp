package com.server.croniot.data.repositories

import com.server.croniot.data.db.daos.TaskDao
import com.server.croniot.data.db.daos.TaskStateInfoDao
import croniot.models.Task
import croniot.models.TaskStateInfo
import croniot.models.dto.TaskStateInfoHistoryEntryDto
import javax.inject.Inject

class TaskRepository @Inject constructor(
    private val taskDao: TaskDao,
    private val taskStateInfoDao: TaskStateInfoDao,
) {

    fun get(deviceUuid: String, taskTypeUid: Long, taskUid: Long): Task? {
        return taskDao.get(deviceUuid, taskTypeUid, taskUid)
    }

    fun createTaskState(taskStateInfo: TaskStateInfo, taskId: Long) {
        taskStateInfoDao.insert(taskStateInfo, taskId)
    }

    fun getId(deviceUuid: String, taskTypeUid: Long, taskUid: Long): Long? =
        taskDao.getId(deviceUuid, taskTypeUid, taskUid)

    fun create(taskTypeId: Long, taskTypeUid: Long): Task? {
        return taskDao.create(taskTypeId, taskTypeUid)
    }

    /** Saves a task created from the app and returns its primary key (what task_state_info.task refers to). */
    fun create(task: Task, taskTypeId: Long): Long = taskDao.insert(task, taskTypeId)

    fun getLatestState(taskId: Long): String? = taskStateInfoDao.latestState(taskId)

    fun getAll(deviceUuid: String): List<Task> {
        return taskDao.getAll(deviceUuid)
    }

    fun getAllStateInfoHistory(
        deviceUuid: String,
        limit: Int,
        before: java.time.OffsetDateTime?,
        beforeId: Long?,
        taskTypeUid: Long? = null,
    ): List<TaskStateInfoHistoryEntryDto> {
        return taskDao.getAllStateInfoHistory(deviceUuid, limit, before, beforeId, taskTypeUid)
    }

    fun getAllStateInfoHistoryCount(
        deviceUuid: String,
        before: java.time.OffsetDateTime?,
        beforeId: Long?,
        taskTypeUid: Long? = null,
    ): Int {
        return taskDao.getAllStateInfoHistoryCount(deviceUuid, before, beforeId, taskTypeUid)
    }
}
