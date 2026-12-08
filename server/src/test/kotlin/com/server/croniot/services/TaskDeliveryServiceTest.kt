package com.server.croniot.services

import com.server.croniot.application.ApplicationScope
import com.server.croniot.data.db.daos.DeviceStatusDao
import com.server.croniot.data.db.daos.DeviceStatusRow
import com.server.croniot.data.db.daos.PendingTask
import com.server.croniot.data.repositories.TaskRepository
import com.server.croniot.mqtt.MqttController
import croniot.models.Task
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class TaskDeliveryServiceTest {

    private val taskRepository: TaskRepository = mockk(relaxUnitFun = true)
    private val deviceStatusDao: DeviceStatusDao = mockk()
    private val applicationScope = ApplicationScope()
    private val now = Instant.parse("2026-12-08T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val policy = TaskDeliveryPolicy(ttl = 15.minutes, retryEvery = 30.seconds, onlineResendDelay = 10.milliseconds)
    private val service = TaskDeliveryService(taskRepository, deviceStatusDao, applicationScope, policy, clock)

    private fun pending(taskId: Long, uid: Long, deviceUuid: String = "dev-1") =
        PendingTask(taskId, deviceUuid, Task(uid = uid, parametersValues = emptyMap(), taskTypeUid = 1L))

    @BeforeEach
    fun setUp() {
        mockkObject(MqttController)
        coEvery { MqttController.sendTaskToDevice(any(), any()) } returns Unit
        coEvery { MqttController.sendNewTaskStateInfo(any(), any(), any(), any()) } returns Unit
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(MqttController)
        applicationScope.shutdown()
    }

    @Test
    fun `a new task expires one ttl from now`() {
        assertEquals(OffsetDateTime.ofInstant(now, ZoneOffset.UTC).plusMinutes(15), service.expiresAt())
    }

    @Test
    fun `a device is online only if device_status says so`() {
        every { deviceStatusDao.get(1L) } returns DeviceStatusRow(online = true, bootId = 3, updatedAt = OffsetDateTime.now())
        every { deviceStatusDao.get(2L) } returns DeviceStatusRow(online = false, bootId = 3, updatedAt = OffsetDateTime.now())
        every { deviceStatusDao.get(3L) } returns null

        assertTrue(service.isOnline(1L))
        assertFalse(service.isOnline(2L))
        assertFalse(service.isOnline(3L), "never reported: offline")
    }

    @Test
    fun `send publishes each task and records only the ones that went out`() = runBlocking {
        coEvery { MqttController.sendTaskToDevice("dev-1", match { it.uid == 11L }) } throws RuntimeException("broker down")

        service.send(listOf(pending(1L, 10L), pending(2L, 11L)))

        coVerify(exactly = 2) { MqttController.sendTaskToDevice("dev-1", any()) }
        verify { taskRepository.markSent(listOf(1L), OffsetDateTime.ofInstant(now, ZoneOffset.UTC)) }
    }

    @Test
    fun `when the device comes online its pending tasks are sent again, in order`() {
        every { taskRepository.pendingTasks("dev-1", any()) } returns listOf(pending(1L, 10L), pending(2L, 11L))

        service.onDeviceOnline("dev-1")

        coVerify(timeout = 2000, ordering = io.mockk.Ordering.ORDERED) {
            MqttController.sendTaskToDevice("dev-1", match { it.uid == 10L })
            MqttController.sendTaskToDevice("dev-1", match { it.uid == 11L })
        }
    }

    @Test
    fun `an expired task is stored as EXPIRED and the app is told`() = runBlocking {
        every { taskRepository.expirePending(any()) } returns listOf(pending(7L, 70L))

        val expired = service.expireDue()

        assertEquals(1, expired.size)
        verify { taskRepository.createTaskState(match { it.state == "EXPIRED" && it.taskUid == 70L }, 7L) }
        coVerify { MqttController.sendNewTaskStateInfo("dev-1", 1L, 70L, match { it.state == "EXPIRED" }) }
    }

    @Test
    fun `the periodic run expires first and then retries what was not sent recently`() = runBlocking {
        every { taskRepository.expirePending(any()) } returns emptyList()
        val nowOdt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC)
        every { taskRepository.pendingTasksToRetry(nowOdt.minusSeconds(30), nowOdt) } returns listOf(pending(3L, 30L))

        service.runOnce()

        coVerify(exactly = 1) { MqttController.sendTaskToDevice("dev-1", match { it.uid == 30L }) }
        verify { taskRepository.markSent(listOf(3L), nowOdt) }
    }

    @Test
    fun `the policy reads its environment variables and ignores bad values`() {
        val policy = TaskDeliveryPolicy.fromEnvironment(
            mapOf(
                "CRONIOT_TASK_TTL_MINUTES" to "60",
                "CRONIOT_TASK_RETRY_SECONDS" to "-5",
                "CRONIOT_TASK_ONLINE_RESEND_DELAY_SECONDS" to "abc",
            ),
        )

        assertEquals(60.minutes, policy.ttl)
        assertEquals(TaskDeliveryPolicy().retryEvery, policy.retryEvery)
        assertEquals(TaskDeliveryPolicy().onlineResendDelay, policy.onlineResendDelay)
    }
}
