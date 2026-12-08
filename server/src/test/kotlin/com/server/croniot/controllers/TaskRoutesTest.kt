package com.server.croniot.controllers

import com.server.croniot.application.ApplicationScope
import com.server.croniot.application.installStatusPages
import com.server.croniot.data.repositories.TaskRepository
import com.server.croniot.mqtt.MqttController
import com.server.croniot.services.DeviceService
import com.server.croniot.services.TaskService
import com.server.croniot.services.TaskTypeService
import croniot.messages.MessageAddTask
import croniot.messages.MessageFactory
import croniot.messages.MessageRequestTaskStateInfoSync
import croniot.models.Device
import croniot.models.Task
import croniot.models.TaskProgressUpdate
import croniot.models.dto.TaskDto
import croniot.models.dto.TaskStateInfoHistoryEntryDto
import croniot.models.errors.DomainError
import croniot.models.errors.ErrorResponse
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import croniot.models.Result as DomainResult

class TaskRoutesTest {

    private val applicationScope = ApplicationScope()

    @BeforeEach
    fun setUp() {
        mockkObject(MqttController)
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(MqttController)
        applicationScope.shutdown()
    }

    private fun Application.testModule(
        taskService: TaskService,
        taskTypeService: TaskTypeService = mockk(),
        deviceService: DeviceService = mockk(),
        taskRepository: TaskRepository = mockk(),
    ) {
        install(ContentNegotiation) { json(MessageFactory.json) }
        installStatusPages()

        val controller = TaskController(
            taskService = taskService,
            taskTypeService = taskTypeService,
            deviceService = deviceService,
            tasksRepository = taskRepository,
            applicationScope = applicationScope,
        )

        routing {
            post("/api/add_task") { controller.addTask(call) }
            get("/taskConfiguration/{deviceUuid}") { controller.getTaskConfigurations(call) }
            get("/taskStateInfoHistory/{deviceUuid}") { controller.getTaskStateInfoHistory(call) }
            get("/taskStateInfoHistoryCount/{deviceUuid}") { controller.getTaskStateInfoHistoryCount(call) }
            post("/api/request_task_state_info_sync") { controller.requestTaskStateInfoSync(call) }
        }
    }

    @Test
    fun `WHEN add_task is called THEN POST add_task delegates to service and returns its Result`() = testApplication {
        val taskService = mockk<TaskService>()
        val captured = slot<MessageAddTask>()
        every { taskService.addTask(capture(captured)) } returns DomainResult(success = true, message = "")
        application { testModule(taskService) }

        val body = MessageAddTask(
            deviceUuid = "device-uuid",
            taskTypeUid = "42",
            parametersValues = mapOf(1L to "v"),
        )
        val response = client.post("/api/add_task") {
            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            setBody(MessageFactory.toJson(body))
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val payload = MessageFactory.fromJson<DomainResult>(response.bodyAsText())
        assertTrue(payload.success)
        assertEquals("device-uuid", captured.captured.deviceUuid)
        assertEquals("42", captured.captured.taskTypeUid)
    }

    @Test
    fun `WHEN service has configurations THEN GET taskConfiguration returns 200 with list`() = testApplication {
        val taskService = mockk<TaskService>()
        val taskDto = TaskDto(uid = 1L, taskTypeUid = 42L)
        every { taskService.getTasksByDeviceUuid("device-uuid") } returns listOf(taskDto)
        application { testModule(taskService) }

        val response = client.get("/taskConfiguration/device-uuid")

        assertEquals(HttpStatusCode.OK, response.status)
        val list = MessageFactory.fromJson<List<TaskDto>>(response.bodyAsText())
        assertEquals(1, list.size)
        assertEquals(42L, list.first().taskTypeUid)
    }

    @Test
    fun `WHEN service returns an empty list THEN GET taskConfiguration returns 404 NOT_FOUND`() = testApplication {
        val taskService = mockk<TaskService>()
        every { taskService.getTasksByDeviceUuid(any()) } returns emptyList()
        application { testModule(taskService) }

        val response = client.get("/taskConfiguration/unknown-device")

        assertEquals(HttpStatusCode.NotFound, response.status)
        val error = MessageFactory.fromJson<ErrorResponse>(response.bodyAsText())
        assertEquals(DomainError.NotFound.CODE, error.code)
        assertTrue(error.message.contains("unknown-device"))
    }

    @Test
    fun `WHEN query params are provided THEN GET taskStateInfoHistory passes them and returns serialized history`() = testApplication {
        val taskService = mockk<TaskService>()
        val entry = TaskStateInfoHistoryEntryDto(
            stateInfoId = 10L,
            taskUid = 100L,
            taskTypeUid = 42L,
            dateTime = ZonedDateTime.of(2026, 4, 20, 10, 0, 0, 0, ZoneOffset.UTC),
            state = "RUNNING",
            progress = 0.5,
            errorMessage = "",
        )
        val expectedBefore = OffsetDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(1745136000000),
            ZoneOffset.UTC,
        )
        every {
            taskService.getTaskStateInfoHistory(
                deviceUuid = "device-uuid",
                limit = 25,
                before = expectedBefore,
                beforeId = 55L,
                taskTypeUid = 42L,
            )
        } returns listOf(entry)
        application { testModule(taskService) }

        val response = client.get(
            "/taskStateInfoHistory/device-uuid" +
                "?limit=25&before=1745136000000&beforeId=55&taskTypeUid=42",
        )

        assertEquals(HttpStatusCode.OK, response.status)
        val history = MessageFactory.fromJson<List<TaskStateInfoHistoryEntryDto>>(response.bodyAsText())
        assertEquals(1, history.size)
        assertEquals(10L, history.first().stateInfoId)
        verify(exactly = 1) {
            taskService.getTaskStateInfoHistory(
                deviceUuid = "device-uuid",
                limit = 25,
                before = expectedBefore,
                beforeId = 55L,
                taskTypeUid = 42L,
            )
        }
    }

    @Test
    fun `WHEN query params are absent THEN GET taskStateInfoHistory defaults limit to 50 and passes null query params`() = testApplication {
        val taskService = mockk<TaskService>()
        every {
            taskService.getTaskStateInfoHistory(
                deviceUuid = "device-uuid",
                limit = 50,
                before = null,
                beforeId = null,
                taskTypeUid = null,
            )
        } returns emptyList()
        application { testModule(taskService) }

        val response = client.get("/taskStateInfoHistory/device-uuid")

        assertEquals(HttpStatusCode.OK, response.status)
        verify(exactly = 1) {
            taskService.getTaskStateInfoHistory(
                deviceUuid = "device-uuid",
                limit = 50,
                before = null,
                beforeId = null,
                taskTypeUid = null,
            )
        }
    }

    @Test
    fun `WHEN taskStateInfoHistoryCount is called THEN GET taskStateInfoHistoryCount returns serialized count`() = testApplication {
        val taskService = mockk<TaskService>()
        every {
            taskService.getTaskStateInfoHistoryCount("device-uuid", any(), any(), any())
        } returns 123
        application { testModule(taskService) }

        val response = client.get("/taskStateInfoHistoryCount/device-uuid")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("123", response.bodyAsText().trim())
    }

    @Test
    fun `WHEN request_task_state_info_sync is called THEN POST request_task_state_info_sync forwards to service and returns its Result`() = testApplication {
        val taskService = mockk<TaskService>()
        every { taskService.requestTaskStateInfoSync("device-uuid", 42L) } returns DomainResult(success = true)
        application { testModule(taskService) }

        val response = client.post("/api/request_task_state_info_sync") {
            header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            setBody(
                MessageFactory.toJson(
                    MessageRequestTaskStateInfoSync(deviceUuid = "device-uuid", taskTypeUid = "42"),
                ),
            )
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val payload = MessageFactory.fromJson<DomainResult>(response.bodyAsText())
        assertTrue(payload.success)
        verify(exactly = 1) { taskService.requestTaskStateInfoSync("device-uuid", 42L) }
    }

    @Test
    fun `WHEN before param is an ISO offset date-time that is not epoch millis THEN GET taskStateInfoHistory parses it`() =
        testApplication {
            val taskService = mockk<TaskService>()
            val expectedBefore = OffsetDateTime.of(2026, 4, 20, 10, 0, 0, 0, ZoneOffset.UTC)
            every {
                taskService.getTaskStateInfoHistory(
                    deviceUuid = "device-uuid",
                    limit = 50,
                    before = expectedBefore,
                    beforeId = null,
                    taskTypeUid = null,
                )
            } returns emptyList()
            application { testModule(taskService) }

            val response = client.get("/taskStateInfoHistory/device-uuid?before=2026-04-20T10:00:00Z")

            assertEquals(HttpStatusCode.OK, response.status)
            verify(exactly = 1) {
                taskService.getTaskStateInfoHistory(
                    deviceUuid = "device-uuid",
                    limit = 50,
                    before = expectedBefore,
                    beforeId = null,
                    taskTypeUid = null,
                )
            }
        }

    @Test
    fun `WHEN before param is unparseable THEN GET taskStateInfoHistory treats it as absent`() = testApplication {
        val taskService = mockk<TaskService>()
        every {
            taskService.getTaskStateInfoHistory(
                deviceUuid = "device-uuid",
                limit = 50,
                before = null,
                beforeId = null,
                taskTypeUid = null,
            )
        } returns emptyList()
        application { testModule(taskService) }

        val response = client.get("/taskStateInfoHistory/device-uuid?before=not-a-date")

        assertEquals(HttpStatusCode.OK, response.status)
        verify(exactly = 1) {
            taskService.getTaskStateInfoHistory(
                deviceUuid = "device-uuid",
                limit = 50,
                before = null,
                beforeId = null,
                taskTypeUid = null,
            )
        }
    }

    private val progressUpdate = TaskProgressUpdate(
        taskTypeUid = 42L,
        taskUid = 1L,
        state = "RUNNING",
        progress = 0.5,
        errorMessage = "",
    )

    @Test
    fun `WHEN the device does not exist THEN addTaskProgress does nothing`() {
        val taskService = mockk<TaskService>()
        val taskTypeService = mockk<TaskTypeService>()
        val deviceService = mockk<DeviceService>()
        val taskRepository = mockk<TaskRepository>()
        every { deviceService.getByUuid("device-uuid") } returns null
        val controller = TaskController(taskService, taskTypeService, deviceService, taskRepository, applicationScope)

        controller.addTaskProgress("device-uuid", progressUpdate)

        verify(exactly = 0) { taskRepository.get(any(), any(), any()) }
        coVerify(exactly = 0) { MqttController.sendNewTask(any(), any()) }
        coVerify(exactly = 0) { MqttController.sendNewTaskStateInfo(any(), any(), any(), any()) }
    }

    @Test
    fun `WHEN the device id cannot be resolved THEN addTaskProgress does nothing`() {
        val taskService = mockk<TaskService>()
        val taskTypeService = mockk<TaskTypeService>()
        val deviceService = mockk<DeviceService>()
        val taskRepository = mockk<TaskRepository>()
        every { deviceService.getByUuid("device-uuid") } returns Device(uuid = "device-uuid", name = "d", iot = true)
        every { deviceService.getId("device-uuid") } returns null
        val controller = TaskController(taskService, taskTypeService, deviceService, taskRepository, applicationScope)

        controller.addTaskProgress("device-uuid", progressUpdate)

        verify(exactly = 0) { taskRepository.get(any(), any(), any()) }
        coVerify(exactly = 0) { MqttController.sendNewTask(any(), any()) }
    }

    @Test
    fun `WHEN the task type id cannot be resolved THEN addTaskProgress does nothing`() {
        val taskService = mockk<TaskService>()
        val taskTypeService = mockk<TaskTypeService>()
        val deviceService = mockk<DeviceService>()
        val taskRepository = mockk<TaskRepository>()
        every { deviceService.getByUuid("device-uuid") } returns Device(uuid = "device-uuid", name = "d", iot = true)
        every { deviceService.getId("device-uuid") } returns 5L
        every { taskTypeService.getId(5L, 42L) } returns null
        val controller = TaskController(taskService, taskTypeService, deviceService, taskRepository, applicationScope)

        controller.addTaskProgress("device-uuid", progressUpdate)

        verify(exactly = 0) { taskRepository.get(any(), any(), any()) }
        coVerify(exactly = 0) { MqttController.sendNewTask(any(), any()) }
    }

    @Test
    fun `WHEN no existing task is found THEN addTaskProgress creates a new task and sends it over MQTT`() {
        val taskService = mockk<TaskService>()
        val taskTypeService = mockk<TaskTypeService>()
        val deviceService = mockk<DeviceService>()
        val taskRepository = mockk<TaskRepository>()
        every { deviceService.getByUuid("device-uuid") } returns Device(uuid = "device-uuid", name = "d", iot = true)
        every { deviceService.getId("device-uuid") } returns 5L
        every { taskTypeService.getId(5L, 42L) } returns 10L
        every { taskRepository.get("device-uuid", 42L, 1L) } returns null
        every { taskService.iotSendTimestamps } returns java.util.concurrent.ConcurrentHashMap()
        val createdTask = Task(uid = 99L, parametersValues = emptyMap(), taskTypeUid = 42L)
        every { taskService.create(10L, 42L) } returns createdTask
        // the task row id (555) is deliberately different from the task type id (10)
        every { taskRepository.getId("device-uuid", 42L, 99L) } returns 555L
        every { taskService.createTaskState(any(), 555L) } returns Unit
        coEvery { MqttController.sendNewTask("device-uuid", any()) } returns Unit
        val controller = TaskController(taskService, taskTypeService, deviceService, taskRepository, applicationScope)

        controller.addTaskProgress("device-uuid", progressUpdate)

        verify(exactly = 1) { taskService.createTaskState(any(), 555L) }
        verify(exactly = 0) { taskService.createTaskState(any(), 10L) }
        coVerify(timeout = 2000, exactly = 1) { MqttController.sendNewTask("device-uuid", any()) }
    }

    @Test
    fun `WHEN new task creation fails THEN addTaskProgress does not send anything over MQTT`() {
        val taskService = mockk<TaskService>()
        val taskTypeService = mockk<TaskTypeService>()
        val deviceService = mockk<DeviceService>()
        val taskRepository = mockk<TaskRepository>()
        every { deviceService.getByUuid("device-uuid") } returns Device(uuid = "device-uuid", name = "d", iot = true)
        every { deviceService.getId("device-uuid") } returns 5L
        every { taskTypeService.getId(5L, 42L) } returns 10L
        every { taskRepository.get("device-uuid", 42L, 1L) } returns null
        every { taskService.iotSendTimestamps } returns java.util.concurrent.ConcurrentHashMap()
        every { taskService.create(10L, 42L) } returns null
        val controller = TaskController(taskService, taskTypeService, deviceService, taskRepository, applicationScope)

        controller.addTaskProgress("device-uuid", progressUpdate)

        coVerify(exactly = 0) { MqttController.sendNewTask(any(), any()) }
    }

    @Test
    fun `WHEN an existing task is found THEN addTaskProgress updates it and sends the new state info over MQTT`() {
        val taskService = mockk<TaskService>()
        val taskTypeService = mockk<TaskTypeService>()
        val deviceService = mockk<DeviceService>()
        val taskRepository = mockk<TaskRepository>()
        every { deviceService.getByUuid("device-uuid") } returns Device(uuid = "device-uuid", name = "d", iot = true)
        every { deviceService.getId("device-uuid") } returns 5L
        every { taskTypeService.getId(5L, 42L) } returns 10L
        val existingTask = Task(uid = 77L, parametersValues = emptyMap(), taskTypeUid = 42L)
        every { taskRepository.get("device-uuid", 42L, 1L) } returns existingTask
        every { taskRepository.getId("device-uuid", 42L, 1L) } returns 555L
        every { taskRepository.getLatestState(555L) } returns "RECEIVED"
        every { taskService.iotSendTimestamps } returns java.util.concurrent.ConcurrentHashMap()
        every { taskService.createTaskState(any(), 555L) } returns Unit
        coEvery { MqttController.sendNewTaskStateInfo("device-uuid", 42L, 1L, any()) } returns Unit
        val controller = TaskController(taskService, taskTypeService, deviceService, taskRepository, applicationScope)

        controller.addTaskProgress("device-uuid", progressUpdate)

        verify(exactly = 1) { taskService.createTaskState(any(), 555L) }
        verify(exactly = 0) { taskService.createTaskState(any(), 10L) }
        coVerify(timeout = 2000, exactly = 1) { MqttController.sendNewTaskStateInfo("device-uuid", 42L, 1L, any()) }
        coVerify(exactly = 0) { MqttController.sendNewTask(any(), any()) }
    }

    private fun controllerWithExistingTask(
        taskService: TaskService,
        taskRepository: TaskRepository,
        latestState: String?,
    ): TaskController {
        val taskTypeService = mockk<TaskTypeService>()
        val deviceService = mockk<DeviceService>()
        every { deviceService.getByUuid("device-uuid") } returns Device(uuid = "device-uuid", name = "d", iot = true)
        every { deviceService.getId("device-uuid") } returns 5L
        every { taskTypeService.getId(5L, 42L) } returns 10L
        every { taskRepository.get("device-uuid", 42L, 1L) } returns
            Task(uid = 1L, parametersValues = emptyMap(), taskTypeUid = 42L)
        every { taskRepository.getId("device-uuid", 42L, 1L) } returns 555L
        every { taskRepository.getLatestState(555L) } returns latestState
        every { taskService.iotSendTimestamps } returns java.util.concurrent.ConcurrentHashMap()
        every { taskService.createTaskState(any(), 555L) } returns Unit
        coEvery { MqttController.sendNewTaskStateInfo("device-uuid", 42L, 1L, any()) } returns Unit
        return TaskController(taskService, taskTypeService, deviceService, taskRepository, applicationScope)
    }

    @Test
    fun `a task that already ended ignores any later state`() {
        val taskService = mockk<TaskService>()
        val taskRepository = mockk<TaskRepository>()
        val controller = controllerWithExistingTask(taskService, taskRepository, latestState = "COMPLETED")

        controller.addTaskProgress("device-uuid", progressUpdate)

        verify(exactly = 0) { taskService.createTaskState(any(), any()) }
        coVerify(exactly = 0) { MqttController.sendNewTaskStateInfo(any(), any(), any(), any()) }
    }

    @Test
    fun `the second copy of a terminal state (MQTT and journal) is stored once`() {
        val taskService = mockk<TaskService>()
        val taskRepository = mockk<TaskRepository>()
        val controller = controllerWithExistingTask(taskService, taskRepository, latestState = "ABORTED")
        val aborted = progressUpdate.copy(state = "ABORTED", progress = 0.0, errorMessage = "restarted")

        controller.addTaskProgress("device-uuid", aborted, fromJournal = true)

        verify(exactly = 0) { taskService.createTaskState(any(), any()) }
    }

    @Test
    fun `a terminal state from the journal ends a running task and reaches the app`() {
        val taskService = mockk<TaskService>()
        val taskRepository = mockk<TaskRepository>()
        val controller = controllerWithExistingTask(taskService, taskRepository, latestState = "RUNNING")
        val error = progressUpdate.copy(state = "ERROR", progress = 0.0, errorMessage = "Invalid duration")

        controller.addTaskProgress("device-uuid", error, fromJournal = true)

        verify(exactly = 1) {
            taskService.createTaskState(match { it.state == "ERROR" && it.errorMessage == "Invalid duration" }, 555L)
        }
        coVerify(timeout = 2000, exactly = 1) { MqttController.sendNewTaskStateInfo("device-uuid", 42L, 1L, any()) }
    }

    @Test
    fun `a terminal state from the journal never creates a task`() {
        val taskService = mockk<TaskService>()
        val taskTypeService = mockk<TaskTypeService>()
        val deviceService = mockk<DeviceService>()
        val taskRepository = mockk<TaskRepository>()
        every { deviceService.getByUuid("device-uuid") } returns Device(uuid = "device-uuid", name = "d", iot = true)
        every { deviceService.getId("device-uuid") } returns 5L
        every { taskTypeService.getId(5L, 42L) } returns 10L
        every { taskRepository.get("device-uuid", 42L, 1L) } returns null
        every { taskService.iotSendTimestamps } returns java.util.concurrent.ConcurrentHashMap()
        val controller = TaskController(taskService, taskTypeService, deviceService, taskRepository, applicationScope)

        controller.addTaskProgress("device-uuid", progressUpdate.copy(state = "COMPLETED"), fromJournal = true)

        verify(exactly = 0) { taskService.create(any(), any()) }
        coVerify(exactly = 0) { MqttController.sendNewTask(any(), any()) }
    }

    @Test
    fun `WHEN the id of the newly created task cannot be found THEN addTaskProgress stores no state and sends nothing`() {
        val taskService = mockk<TaskService>()
        val taskTypeService = mockk<TaskTypeService>()
        val deviceService = mockk<DeviceService>()
        val taskRepository = mockk<TaskRepository>()
        every { deviceService.getByUuid("device-uuid") } returns Device(uuid = "device-uuid", name = "d", iot = true)
        every { deviceService.getId("device-uuid") } returns 5L
        every { taskTypeService.getId(5L, 42L) } returns 10L
        every { taskRepository.get("device-uuid", 42L, 1L) } returns null
        every { taskService.iotSendTimestamps } returns java.util.concurrent.ConcurrentHashMap()
        every { taskService.create(10L, 42L) } returns Task(uid = 99L, parametersValues = emptyMap(), taskTypeUid = 42L)
        every { taskRepository.getId("device-uuid", 42L, 99L) } returns null
        val controller = TaskController(taskService, taskTypeService, deviceService, taskRepository, applicationScope)

        controller.addTaskProgress("device-uuid", progressUpdate)

        verify(exactly = 0) { taskService.createTaskState(any(), any()) }
        coVerify(exactly = 0) { MqttController.sendNewTask(any(), any()) }
    }

    @Test
    fun `WHEN the id of an existing task cannot be found THEN addTaskProgress stores no state and sends nothing`() {
        val taskService = mockk<TaskService>()
        val taskTypeService = mockk<TaskTypeService>()
        val deviceService = mockk<DeviceService>()
        val taskRepository = mockk<TaskRepository>()
        every { deviceService.getByUuid("device-uuid") } returns Device(uuid = "device-uuid", name = "d", iot = true)
        every { deviceService.getId("device-uuid") } returns 5L
        every { taskTypeService.getId(5L, 42L) } returns 10L
        every { taskRepository.get("device-uuid", 42L, 1L) } returns
            Task(uid = 77L, parametersValues = emptyMap(), taskTypeUid = 42L)
        every { taskRepository.getId("device-uuid", 42L, 1L) } returns null
        every { taskService.iotSendTimestamps } returns java.util.concurrent.ConcurrentHashMap()
        val controller = TaskController(taskService, taskTypeService, deviceService, taskRepository, applicationScope)

        controller.addTaskProgress("device-uuid", progressUpdate)

        verify(exactly = 0) { taskService.createTaskState(any(), any()) }
        coVerify(exactly = 0) { MqttController.sendNewTaskStateInfo(any(), any(), any(), any()) }
    }

    @Test
    fun `WHEN a dependency throws an exception THEN addTaskProgress swallows it`() {
        val taskService = mockk<TaskService>()
        val taskTypeService = mockk<TaskTypeService>()
        val deviceService = mockk<DeviceService>()
        val taskRepository = mockk<TaskRepository>()
        every { deviceService.getByUuid("device-uuid") } throws RuntimeException("boom")
        val controller = TaskController(taskService, taskTypeService, deviceService, taskRepository, applicationScope)

        controller.addTaskProgress("device-uuid", progressUpdate)

        coVerify(exactly = 0) { MqttController.sendNewTask(any(), any()) }
        coVerify(exactly = 0) { MqttController.sendNewTaskStateInfo(any(), any(), any(), any()) }
    }
}
