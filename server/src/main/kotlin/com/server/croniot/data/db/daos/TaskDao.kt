package com.server.croniot.data.db.daos

import croniot.models.Task
import croniot.models.dto.TaskStateInfoHistoryEntryDto

interface TaskDao {

    fun create(taskTypeId: Long, taskTypeUid: Long): Task?

    /**
     * Saves a task created from the app: its row (with [Task.uid]) and its parameter values.
     * Returns the primary key of the new row.
     */
    fun insert(task: Task, taskTypeId: Long): Long

    fun get(deviceUuid: String, taskTypeUid: Long, taskUid: Long): Task?

    /** Primary key of the task in the database (what task_state_info.task refers to), or null. */
    fun getId(deviceUuid: String, taskTypeUid: Long, taskUid: Long): Long?

    fun getAll(deviceUuid: String): List<Task>

    fun getAllStateInfoHistory(
        deviceUuid: String,
        limit: Int,
        before: java.time.OffsetDateTime?,
        beforeId: Long?,
        taskTypeUid: Long? = null,
    ): List<TaskStateInfoHistoryEntryDto>

    fun getAllStateInfoHistoryCount(
        deviceUuid: String,
        before: java.time.OffsetDateTime?,
        beforeId: Long?,
        taskTypeUid: Long? = null,
    ): Int
}
