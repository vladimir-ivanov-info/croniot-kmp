package com.server.croniot.http

import com.server.croniot.application.ApplicationScope
import com.server.croniot.mqtt.MqttController
import com.server.croniot.mqtt.SensorInterestRegistry
import com.server.croniot.services.DeviceService
import croniot.messages.MessageSensorData
import croniot.models.Device
import croniot.models.dto.SensorDataDto
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class SensorsDataControllerTest {

    private val deviceService: DeviceService = mockk()
    private val applicationScope = ApplicationScope()
    private val interest: SensorInterestRegistry = mockk { every { isWanted(any()) } returns true }
    private val controller = SensorsDataController(deviceService, applicationScope, interest)

    @BeforeEach
    fun setUp() {
        mockkObject(MqttController)
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(MqttController)
        applicationScope.shutdown()
    }

    @Test
    fun `WHEN the device exists THEN processSensorData forwards to MqttController`() {
        val device = Device(uuid = "device-uuid", name = "d", iot = true)
        every { deviceService.getLazy("device-uuid") } returns device
        val captured = slot<SensorDataDto>()
        coEvery { MqttController.sendSensorData(capture(captured)) } returns Unit

        controller.processSensorData("device-uuid", MessageSensorData(sensorTypeUid = 7L, value = "23.5"))

        coVerify(timeout = 2000, exactly = 1) { MqttController.sendSensorData(any()) }
        assertEquals("device-uuid", captured.captured.deviceUuid)
        assertEquals(7L, captured.captured.sensorTypeUid)
        assertEquals("23.5", captured.captured.value)
    }

    @Test
    fun `WHEN the device does not exist THEN processSensorData does not forward to MqttController`() {
        every { deviceService.getLazy("unknown-device") } returns null

        controller.processSensorData("unknown-device", MessageSensorData(sensorTypeUid = 7L, value = "23.5"))

        coVerify(exactly = 0) { MqttController.sendSensorData(any()) }
    }

    @Test
    fun `WHEN the topic is a device sensor_data topic THEN the uuid is extracted`() {
        assertEquals("watering_system_3", SensorsDataController.deviceUuidFromTopic("/watering_system_3/sensor_data"))
    }

    @Test
    fun `WHEN the topic is not a device sensor_data topic THEN no uuid is returned`() {
        assertNull(SensorsDataController.deviceUuidFromTopic("/server_to_app/device-uuid/sensor_data"))
        assertNull(SensorsDataController.deviceUuidFromTopic("//sensor_data"))
        assertNull(SensorsDataController.deviceUuidFromTopic("/device-uuid/other"))
        assertNull(SensorsDataController.deviceUuidFromTopic("device-uuid/sensor_data"))
    }

    @Test
    fun `WHEN no app is watching the device THEN processSensorData does not forward`() {
        every { interest.isWanted("device-uuid") } returns false
        every { deviceService.getLazy("device-uuid") } returns Device(uuid = "device-uuid", name = "d", iot = true)

        controller.processSensorData("device-uuid", MessageSensorData(sensorTypeUid = 7L, value = "23.5"))

        coVerify(exactly = 0) { MqttController.sendSensorData(any()) }
    }
}
