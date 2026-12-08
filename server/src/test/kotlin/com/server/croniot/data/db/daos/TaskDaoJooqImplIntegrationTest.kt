package com.server.croniot.data.db.daos

import com.server.croniot.data.db.entities.DeviceEntity
import com.server.croniot.testsupport.PostgresTestcontainer
import croniot.models.Account
import croniot.models.Task
import croniot.models.TaskStateInfo
import croniot.models.TaskType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

class TaskDaoJooqImplIntegrationTest {

    private val accountDao = AccountJooqDaoImpl(PostgresTestcontainer.dsl)
    private val deviceDao = DeviceJooqDaoImpl(PostgresTestcontainer.dsl)
    private val taskTypeDao = TaskTypeDaoJooqImpl(PostgresTestcontainer.dsl)
    private val stateInfoDao = TaskStateInfoDaoJooqImpl(PostgresTestcontainer.dsl)
    private val dao = TaskDaoJooqImpl(PostgresTestcontainer.dsl)

    @BeforeEach
    fun setUp() {
        PostgresTestcontainer.reset()
    }

    @Test
    fun `nextUid hands out increasing uids above the old random range and within an int`() {
        val first = dao.nextUid()
        val second = dao.nextUid()

        assertTrue(first > 10_000_000L, "above Random.nextLong(1, 10000001) of the old uids")
        assertTrue(second > first)
        assertTrue(second <= Int.MAX_VALUE.toLong(), "the device reads taskUid as an int")
    }

    @Test
    fun `two tasks cannot share a uid`() {
        val (_, taskTypeId) = insertTaskType(deviceUuid = "dev-unique", taskTypeUid = 1L)
        dao.insert(Task(uid = 777L, parametersValues = emptyMap(), taskTypeUid = 1L), taskTypeId)

        val duplicate = runCatching {
            dao.insert(Task(uid = 777L, parametersValues = emptyMap(), taskTypeUid = 1L), taskTypeId)
        }

        assertTrue(duplicate.isFailure, "uq_task_uid rejects a repeated uid")
    }

    @Test
    fun `a queued task stays pending until delivered, and only online devices get retries`() {
        val (deviceUuid, taskTypeId) = insertTaskType(deviceUuid = "dev-queue", taskTypeUid = 1L)
        val now = OffsetDateTime.now()
        val taskId = dao.insert(Task(uid = 900L, parametersValues = emptyMap(), taskTypeUid = 1L), taskTypeId, now.plusMinutes(15))
        dao.insert(Task(uid = 901L, parametersValues = emptyMap(), taskTypeUid = 1L), taskTypeId) // history, not queued

        assertEquals(listOf(900L), dao.pendingTasks(deviceUuid, now).map { it.task.uid })
        // device_status has no row: offline, so no periodic retry.
        assertTrue(dao.pendingTasksToRetry(now, now).isEmpty())

        val deviceId = PostgresTestcontainer.dsl.fetchOne("SELECT id FROM device WHERE uuid = ?", deviceUuid)!!.getValue("id") as Long
        DeviceStatusDao(PostgresTestcontainer.dsl).upsert(deviceId, online = true, bootId = 1)
        assertEquals(listOf(900L), dao.pendingTasksToRetry(now, now).map { it.task.uid })

        dao.markSent(listOf(taskId), now)
        assertTrue(dao.pendingTasksToRetry(sentBefore = now.minusSeconds(30), now = now).isEmpty(), "just sent")

        assertTrue(dao.markDelivered(taskId))
        assertFalse(dao.markDelivered(taskId))
        assertTrue(dao.pendingTasks(deviceUuid, now).isEmpty())
    }

    @Test
    fun `expirePending takes the due tasks out of the queue once`() {
        val (deviceUuid, taskTypeId) = insertTaskType(deviceUuid = "dev-expire", taskTypeUid = 2L)
        val now = OffsetDateTime.now()
        dao.insert(Task(uid = 910L, parametersValues = emptyMap(), taskTypeUid = 2L), taskTypeId, now.minusSeconds(1))
        dao.insert(Task(uid = 911L, parametersValues = emptyMap(), taskTypeUid = 2L), taskTypeId, now.plusMinutes(5))

        val expired = dao.expirePending(now)

        assertEquals(listOf(910L), expired.map { it.task.uid })
        assertEquals(deviceUuid, expired.single().deviceUuid)
        assertEquals(2L, expired.single().task.taskTypeUid)
        assertTrue(dao.expirePending(now).isEmpty())
        assertEquals(listOf(911L), dao.pendingTasks(deviceUuid, now).map { it.task.uid })
    }

    @Test
    fun `WHEN deviceUuid, taskTypeUid and taskUid match THEN get returns the task, otherwise null`() {
        val (deviceUuid, taskTypeId) = insertTaskType(deviceUuid = "dev-1", taskTypeUid = 42L)
        val created = createTask(taskTypeId, 42L)

        val found = dao.get(deviceUuid, 42L, created.uid)
        assertNotNull(found)
        assertEquals(created.uid, found!!.uid)
        assertEquals(42L, found.taskTypeUid)

        assertNull(dao.get(deviceUuid, 42L, 999L))
        assertNull(dao.get("wrong-device", 42L, created.uid))
        assertNull(dao.get(deviceUuid, 7L, created.uid))
    }

    @Test
    fun `WHEN device has tasks THEN getAll returns them with the most recent state info attached`() {
        val (deviceUuid, taskTypeId) = insertTaskType(deviceUuid = "dev-gall", taskTypeUid = 1L)
        val created = createTask(taskTypeId, 1L)
        val taskId = taskIdForUid(created.uid)

        val early = ZonedDateTime.of(2026, 4, 20, 9, 0, 0, 0, ZoneOffset.UTC)
        val late = early.plusHours(1)
        stateInfoDao.insert(stateInfo(created.uid, early, "STARTED", 0.0), taskId)
        stateInfoDao.insert(stateInfo(created.uid, late, "RUNNING", 0.5), taskId)

        val all = dao.getAll(deviceUuid)
        val retrieved = all.single()
        assertEquals(created.uid, retrieved.uid)
        assertEquals("RUNNING", retrieved.mostRecentStateInfo?.state)
        assertEquals(0.5, retrieved.mostRecentStateInfo?.progress)
    }

    @Test
    fun `WHEN the device has no tasks THEN getAll returns an empty list`() {
        val (deviceUuid, _) = insertTaskType(deviceUuid = "dev-empty", taskTypeUid = 1L)
        assertTrue(dao.getAll(deviceUuid).isEmpty())
        assertTrue(dao.getAll("missing-device").isEmpty())
    }

    @Test
    fun `WHEN getAllStateInfoHistory is called THEN it orders by dateTime desc, id desc and respects the limit`() {
        val (deviceUuid, taskTypeId) = insertTaskType(deviceUuid = "dev-hist", taskTypeUid = 1L)
        val task = createTask(taskTypeId, 1L)
        val taskId = taskIdForUid(task.uid)

        val t0 = ZonedDateTime.of(2026, 4, 20, 8, 0, 0, 0, ZoneOffset.UTC)
        val t1 = t0.plusHours(1)
        val t2 = t0.plusHours(2)
        stateInfoDao.insert(stateInfo(task.uid, t0, "A", 0.0), taskId)
        stateInfoDao.insert(stateInfo(task.uid, t1, "B", 0.1), taskId)
        stateInfoDao.insert(stateInfo(task.uid, t2, "C", 0.9), taskId)

        val all = dao.getAllStateInfoHistory(deviceUuid, limit = 50, before = null, beforeId = null)
        assertEquals(listOf("C", "B", "A"), all.map { it.state })

        val page = dao.getAllStateInfoHistory(deviceUuid, limit = 2, before = null, beforeId = null)
        assertEquals(2, page.size)
        assertEquals(listOf("C", "B"), page.map { it.state })
    }

    @Test
    fun `WHEN before and beforeId are given THEN getAllStateInfoHistory uses them as a cursor with id tiebreaker on ties`() {
        val (deviceUuid, taskTypeId) = insertTaskType(deviceUuid = "dev-cursor", taskTypeUid = 1L)
        val task = createTask(taskTypeId, 1L)
        val taskId = taskIdForUid(task.uid)

        val t0 = ZonedDateTime.of(2026, 4, 20, 12, 0, 0, 0, ZoneOffset.UTC)
        stateInfoDao.insert(stateInfo(task.uid, t0.minusHours(1), "OLDEST", 0.0), taskId)
        stateInfoDao.insert(stateInfo(task.uid, t0, "MIDDLE", 0.5), taskId)
        stateInfoDao.insert(stateInfo(task.uid, t0.plusHours(1), "NEWEST", 1.0), taskId)

        // With beforeId = null, the DAO falls back to Long.MAX_VALUE, so rows with
        // DATE_TIME == before are INCLUDED (id < MAX_VALUE always holds).
        val beforeMiddle = t0.toOffsetDateTime()
        val withTimestampEqual = dao.getAllStateInfoHistory(
            deviceUuid,
            50,
            before = beforeMiddle,
            beforeId = null,
        )
        assertEquals(listOf("MIDDLE", "OLDEST"), withTimestampEqual.map { it.state })

        // With beforeId = MIDDLE's id, the tiebreaker excludes MIDDLE itself.
        val middleEntry = withTimestampEqual.single { it.state == "MIDDLE" }
        val strictlyBefore = dao.getAllStateInfoHistory(
            deviceUuid,
            limit = 50,
            before = beforeMiddle,
            beforeId = middleEntry.stateInfoId,
        )
        assertEquals(listOf("OLDEST"), strictlyBefore.map { it.state })
    }

    @Test
    fun `WHEN taskTypeUid is given THEN getAllStateInfoHistory filters by it`() {
        val accountId = insertAccount()
        val deviceId = deviceDao.insert(device(accountId, "dev-filter"))
        val ttA = taskTypeDao.upsert(TaskType(uid = 1L, name = "A", description = ""), deviceId)
        val ttB = taskTypeDao.upsert(TaskType(uid = 2L, name = "B", description = ""), deviceId)
        val taskA = createTask(ttA, 1L)
        val taskB = createTask(ttB, 2L)

        val t = ZonedDateTime.of(2026, 4, 20, 10, 0, 0, 0, ZoneOffset.UTC)
        stateInfoDao.insert(stateInfo(taskA.uid, t, "for-A", 0.0), taskIdForUid(taskA.uid))
        stateInfoDao.insert(stateInfo(taskB.uid, t, "for-B", 0.0), taskIdForUid(taskB.uid))

        val onlyA = dao.getAllStateInfoHistory("dev-filter", 50, null, null, taskTypeUid = 1L)
        assertEquals(listOf("for-A"), onlyA.map { it.state })
    }

    @Test
    fun `WHEN filters are applied THEN getAllStateInfoHistoryCount mirrors the filters of getAllStateInfoHistory`() {
        val (deviceUuid, taskTypeId) = insertTaskType(deviceUuid = "dev-count", taskTypeUid = 1L)
        val task = createTask(taskTypeId, 1L)
        val taskId = taskIdForUid(task.uid)
        val t = ZonedDateTime.of(2026, 4, 20, 10, 0, 0, 0, ZoneOffset.UTC)
        stateInfoDao.insert(stateInfo(task.uid, t.minusHours(2), "A", 0.0), taskId)
        stateInfoDao.insert(stateInfo(task.uid, t.minusHours(1), "B", 0.0), taskId)
        stateInfoDao.insert(stateInfo(task.uid, t, "C", 0.0), taskId)

        assertEquals(3, dao.getAllStateInfoHistoryCount(deviceUuid, null, null))
        // Strictly before t: only A and B, since beforeId < C's id excludes C on the tiebreaker.
        val cEntry = dao
            .getAllStateInfoHistory(deviceUuid, 50, null, null)
            .single { it.state == "C" }
        assertEquals(
            2,
            dao.getAllStateInfoHistoryCount(
                deviceUuid,
                before = t.toOffsetDateTime(),
                beforeId = cEntry.stateInfoId,
            ),
        )
        assertEquals(0, dao.getAllStateInfoHistoryCount(deviceUuid, null, null, taskTypeUid = 999L))
    }

    @Test
    fun `insert saves a task from the app with its uid and parameter values`() {
        val (deviceUuid, taskTypeId) = insertTaskType(deviceUuid = "dev-insert", taskTypeUid = 3L)
        PostgresTestcontainer.dsl.execute(
            "INSERT INTO parameter_task (uid, name, type, task_type) VALUES (5, 'duration', 'number', ?)",
            taskTypeId,
        )
        val duration = croniot.models.ParameterTask(uid = 5L, name = "duration", type = "number", unit = "", description = "")
        val unknown = croniot.models.ParameterTask(uid = 6L, name = "other", type = "number", unit = "", description = "")
        val task = Task(uid = 1234L, parametersValues = mapOf(duration to "30", unknown to "x"), taskTypeUid = 3L)

        val taskId = dao.insert(task, taskTypeId)

        assertEquals(taskId, dao.getId(deviceUuid, 3L, 1234L))
        val found = dao.get(deviceUuid, 3L, 1234L)!!
        assertEquals(mapOf(5L to "30"), found.parametersValues.mapKeys { it.key.uid })
    }

    @Test
    fun `latestState returns the newest state of the task`() {
        val (deviceUuid, taskTypeId) = insertTaskType(deviceUuid = "dev-latest", taskTypeUid = 1L)
        val taskId = dao.insert(Task(uid = 55L, parametersValues = emptyMap(), taskTypeUid = 1L), taskTypeId)
        val t = ZonedDateTime.of(2026, 1, 1, 12, 0, 0, 0, ZoneOffset.UTC)

        assertNull(stateInfoDao.latestState(taskId))
        stateInfoDao.insert(stateInfo(55L, t, "RUNNING", 50.0), taskId)
        stateInfoDao.insert(stateInfo(55L, t.plusSeconds(1), "COMPLETED", 100.0), taskId)
        // Same time as the last one: the later insert wins.
        stateInfoDao.insert(stateInfo(55L, t.plusSeconds(1), "ERROR", 0.0), taskId)

        assertEquals("ERROR", stateInfoDao.latestState(taskId))
        assertEquals(taskId, dao.getId(deviceUuid, 1L, 55L))
    }

    @Test
    fun `WHEN taskId does not exist THEN TaskStateInfoDao insert rejects it`() {
        val stateInfo = stateInfo(
            taskUid = 1L,
            dateTime = ZonedDateTime.now(ZoneId.systemDefault()),
            state = "S",
            progress = 0.0,
        )
        try {
            stateInfoDao.insert(stateInfo, taskId = 99_999L)
            error("expected IllegalArgumentException")
        } catch (ex: Exception) {
            val cause = (ex as? IllegalArgumentException) ?: (ex.cause as? IllegalArgumentException)
            assertNotNull(cause, "expected IllegalArgumentException (possibly wrapped), got $ex")
            assertTrue(cause!!.message?.contains("99999") == true)
        }
    }

    private fun insertAccount(email: String = "user@example.com"): Long = accountDao.insert(
        Account(uuid = "uuid-$email", nickname = "nick", email = email, devices = mutableListOf()),
        password = "pwd",
    )

    private fun device(accountId: Long, uuid: String = "device-uuid") = DeviceEntity(
        uuid = uuid,
        name = "name",
        description = "desc",
        iot = false,
        accountId = accountId,
    )

    private fun insertTaskType(
        deviceUuid: String = "device-uuid",
        taskTypeUid: Long = 1L,
        email: String = "user-$deviceUuid@example.com",
    ): Pair<String, Long> {
        val accountId = insertAccount(email)
        val deviceId = deviceDao.insert(device(accountId, deviceUuid))
        val taskTypeId = taskTypeDao.upsert(
            TaskType(uid = taskTypeUid, name = "tt-$taskTypeUid", description = ""),
            deviceId = deviceId,
        )
        return deviceUuid to taskTypeId
    }

    private fun createTask(taskTypeId: Long, taskTypeUid: Long): Task {
        val task = Task(uid = dao.nextUid(), parametersValues = emptyMap(), taskTypeUid = taskTypeUid)
        dao.insert(task, taskTypeId)
        return task
    }

    private fun taskIdForUid(taskUid: Long): Long =
        PostgresTestcontainer.dsl
            .fetchOne("SELECT id FROM task WHERE uid = ?", taskUid)!!
            .getValue("id") as Long

    private fun stateInfo(
        taskUid: Long,
        dateTime: ZonedDateTime,
        state: String,
        progress: Double,
        errorMessage: String = "",
    ): TaskStateInfo = TaskStateInfo(
        taskUid = taskUid,
        dateTime = dateTime,
        state = state,
        progress = progress,
        errorMessage = errorMessage,
    )
}
