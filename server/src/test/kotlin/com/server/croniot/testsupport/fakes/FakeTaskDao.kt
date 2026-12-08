package com.server.croniot.testsupport.fakes

import com.server.croniot.data.db.daos.PendingTask
import com.server.croniot.data.db.daos.TaskDao
import croniot.models.Task
import croniot.models.dto.TaskStateInfoHistoryEntryDto
import java.time.OffsetDateTime

/**
 * In-memory fake of [TaskDao]. Tasks are stored per device uuid (as the real table associates
 * them via the device -> task type -> task chain), even though the [Task] domain model itself
 * doesn't carry a device uuid.
 */
class FakeTaskDao : TaskDao {

    private val byDeviceUuid = mutableMapOf<String, MutableList<Task>>()
    private val historyByDeviceUuid = mutableMapOf<String, MutableList<TaskStateInfoHistoryEntryDto>>()
    private var nextUid = 1L

    /** Tasks passed to [insert], in order, for tests to assert on directly. */
    val insertedTasks = mutableListOf<Task>()

    fun seed(deviceUuid: String, task: Task) {
        byDeviceUuid.getOrPut(deviceUuid) { mutableListOf() }.add(task)
    }

    fun seedHistory(deviceUuid: String, entry: TaskStateInfoHistoryEntryDto) {
        historyByDeviceUuid.getOrPut(deviceUuid) { mutableListOf() }.add(entry)
    }

    override fun nextUid(): Long = nextUid++

    override fun insert(task: Task, taskTypeId: Long, expiresAt: OffsetDateTime?): Long {
        insertedTasks.add(task)
        return task.uid
    }

    // The delivery queue is covered by TaskDaoJooqImplIntegrationTest against Postgres.
    override fun markDelivered(taskId: Long): Boolean = false

    override fun markSent(taskIds: Collection<Long>, at: OffsetDateTime) {}

    override fun pendingTasks(deviceUuid: String, now: OffsetDateTime): List<PendingTask> = emptyList()

    override fun pendingTasksToRetry(sentBefore: OffsetDateTime, now: OffsetDateTime): List<PendingTask> = emptyList()

    override fun expirePending(now: OffsetDateTime): List<PendingTask> = emptyList()

    override fun get(deviceUuid: String, taskTypeUid: Long, taskUid: Long): Task? =
        byDeviceUuid[deviceUuid]?.firstOrNull { it.taskTypeUid == taskTypeUid && it.uid == taskUid }

    /**
     * Database id of a seeded task: its 1-based position among the device's tasks, which is
     * deliberately different from its uid so tests catch a uid or task-type id used by mistake.
     */
    override fun getId(deviceUuid: String, taskTypeUid: Long, taskUid: Long): Long? {
        val tasks = byDeviceUuid[deviceUuid] ?: return null
        val index = tasks.indexOfFirst { it.taskTypeUid == taskTypeUid && it.uid == taskUid }
        return if (index >= 0) index + 1000L else null
    }

    override fun getAll(deviceUuid: String): List<Task> = byDeviceUuid[deviceUuid] ?: emptyList()

    override fun getAllStateInfoHistory(
        deviceUuid: String,
        limit: Int,
        before: OffsetDateTime?,
        beforeId: Long?,
        taskTypeUid: Long?,
    ): List<TaskStateInfoHistoryEntryDto> =
        (historyByDeviceUuid[deviceUuid] ?: emptyList())
            .filter { taskTypeUid == null || it.taskTypeUid == taskTypeUid }
            .take(limit)

    override fun getAllStateInfoHistoryCount(
        deviceUuid: String,
        before: OffsetDateTime?,
        beforeId: Long?,
        taskTypeUid: Long?,
    ): Int =
        (historyByDeviceUuid[deviceUuid] ?: emptyList())
            .count { taskTypeUid == null || it.taskTypeUid == taskTypeUid }
}
