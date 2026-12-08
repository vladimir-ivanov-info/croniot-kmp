package com.server.croniot.data.db.daos

import croniot.models.Task
import croniot.models.dto.TaskStateInfoHistoryEntryDto
import java.time.OffsetDateTime

/** A task waiting to be delivered to its device (ADR 0016). */
data class PendingTask(val taskId: Long, val deviceUuid: String, val task: Task)

interface TaskDao {

    /** A new, unique task uid (sequence `task_uid_seq`, at most 2^31-1 because the device reads an int). */
    fun nextUid(): Long

    /**
     * Saves a task created from the app: its row (with [Task.uid]) and its parameter values.
     * With [expiresAt] the task enters the delivery queue (pending until the device reports a
     * state for it, or until it expires). Returns the primary key of the new row.
     */
    fun insert(task: Task, taskTypeId: Long, expiresAt: OffsetDateTime? = null): Long

    /** Takes the task out of the delivery queue. True if it was pending. */
    fun markDelivered(taskId: Long): Boolean

    /** Records that the tasks were just published to their device. */
    fun markSent(taskIds: Collection<Long>, at: OffsetDateTime)

    /** The device's pending tasks that have not expired at [now], oldest first. */
    fun pendingTasks(deviceUuid: String, now: OffsetDateTime): List<PendingTask>

    /**
     * Pending, unexpired tasks of devices that are online (device_status) and that were last
     * published before [sentBefore] (or never), oldest first.
     */
    fun pendingTasksToRetry(sentBefore: OffsetDateTime, now: OffsetDateTime): List<PendingTask>

    /** Takes out of the queue every pending task whose expiry is at or before [now] and returns them. */
    fun expirePending(now: OffsetDateTime): List<PendingTask>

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
