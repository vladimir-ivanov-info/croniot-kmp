package com.server.croniot.http

import Global
import MqttHandler
import com.server.croniot.application.ApplicationScope
import com.server.croniot.mqtt.BinaryMqttSubscriber
import com.server.croniot.mqtt.MqttController
import com.server.croniot.mqtt.MqttDataProcessorSensor
import com.server.croniot.services.DeviceService
import croniot.messages.MessageSensorData
import croniot.models.dto.SensorDataDto
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.time.ZonedDateTime

class SensorsDataController(
    private val deviceService: DeviceService,
    private val applicationScope: ApplicationScope,
) {

    // One wildcard subscription instead of one client per device: a device registered after
    // the server started is covered with no extra step (the per-device version only knew the
    // devices that existed at startup, so a new board stayed "offline" until a restart).
    // QoS and JSON string payloads are what MqttHandler used for this stream.
    fun start() {
        val mqttClient = MqttClient(
            Global.secrets.mqttBrokerUrl,
            Global.secrets.mqttClientId + Global.generateUniqueString(8),
            MemoryPersistence()
        )
        BinaryMqttSubscriber(mqttClient, TOPIC_FILTER, MqttHandler.DEFAULT_QOS, applicationScope) { topic, payload ->
            val deviceUuid = deviceUuidFromTopic(topic) ?: return@BinaryMqttSubscriber
            MqttDataProcessorSensor(deviceUuid, this@SensorsDataController)
                .process(topic, String(payload, Charsets.UTF_8))
        }
    }

    fun processSensorData(deviceUuid: String, messageSensorData: MessageSensorData) {
        val sensorDataDto = SensorDataDto(
            deviceUuid,
            messageSensorData.sensorTypeUid,
            messageSensorData.value,
            ZonedDateTime.now()
        )

        val device = deviceService.getLazy(deviceUuid)
        device?.let {
            applicationScope.launch {
                MqttController.sendSensorData(sensorDataDto)
            }
        }
    }

    companion object {
        // "/<deviceUuid>/sensor_data". "+" matches exactly one level, so the server-to-app
        // topics (/server_to_app/<uuid>/sensor_data) are not matched.
        const val TOPIC_FILTER = "/+/sensor_data"
        private const val TOPIC_SUFFIX = "/sensor_data"

        fun deviceUuidFromTopic(topic: String): String? {
            if (!topic.startsWith("/") || !topic.endsWith(TOPIC_SUFFIX)) return null
            val uuid = topic.removePrefix("/").removeSuffix(TOPIC_SUFFIX)
            return uuid.takeIf { it.isNotBlank() && '/' !in it }
        }
    }
}
