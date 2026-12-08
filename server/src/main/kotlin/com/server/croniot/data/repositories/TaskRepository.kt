package com.server.croniot.data.repositories

import com.server.croniot.data.db.daos.PendingTask
import com.server.croniot.data.db.daos.TaskDao
import com.server.croniot.data.db.daos.TaskStateInfoDao
import croniot.models.Task
import croniot.models.TaskStateInfo
import croniot.models.dto.TaskStateInfoHistoryEntryDto
import java.time.OffsetDateTime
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

    /** A new, unique task uid (ADR 0016). */
    fun nextUid(): Long = taskDao.nextUid()

    /**
     * Saves a task created from the app and returns its primary key (what task_state_info.task
     * refers to). With [expiresAt] it enters the delivery queue.
     */
    fun create(task: Task, taskTypeId: Long, expiresAt: OffsetDateTime? = null): Long =
        taskDao.insert(task, taskTypeId, expiresAt)

    fun markDelivered(taskId: Long): Boolean = taskDao.markDelivered(taskId)

    fun markSent(taskIds: Collection<Long>, at: OffsetDateTime) = taskDao.markSent(taskIds, at)

    fun pendingTasks(deviceUuid: String, now: OffsetDateTime): List<PendingTask> = taskDao.pendingTasks(deviceUuid, now)

    fun pendingTasksToRetry(sentBefore: OffsetDateTime, now: OffsetDateTime): List<PendingTask> =
        taskDao.pendingTasksToRetry(sentBefore, now)

    fun expirePending(now: OffsetDateTime): List<PendingTask> = taskDao.expirePending(now)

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
