package com.croniot.client.data.source.sensors

import MqttHandler
import Outcome
import com.croniot.client.core.config.ServerConfig
import com.croniot.client.data.source.remote.http.HostHolder
import com.croniot.client.domain.models.ConnectionError
import com.croniot.client.domain.models.SensorData
import com.croniot.client.core.util.StringUtil.generateUniqueString
import com.croniot.client.data.source.remote.mappers.toDomain
import croniot.models.MqttTopics
import com.croniot.client.data.util.TaggingSocketFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import java.util.concurrent.ConcurrentHashMap

class RemoteSensorDataSourceImpl(
    private val appScope: CoroutineScope,
    private val hostHolder: HostHolder,
) : RemoteSensorDataSource {

    private val handlersByDevice = ConcurrentHashMap<String, MqttHandler>()
    private val heartbeatsByDevice = ConcurrentHashMap<String, Job>()

    override suspend fun listenDeviceSensors(
        deviceUuid: String,
    ): Outcome<Flow<SensorData>, ConnectionError> = withContext(Dispatchers.IO) {
        val clientId = ServerConfig.mqttClientId + generateUniqueString(8)
        // Same host as the HTTP client (HostHolder), so the two can never point at different servers.
        val brokerUrl = "tcp://${hostHolder.host}:${ServerConfig.MQTT_PORT}"

        try {
            val mqttClient = MqttClient(brokerUrl, clientId, null)
            val topic = MqttTopics.sensorData(deviceUuid)
            val sensorDataFlow = MutableSharedFlow<SensorData>(extraBufferCapacity = 64)
            val handler = MqttHandler(
                mqttClient = mqttClient,
                mqttDataProcessor = MqttProcessorSensorData(onNewSensorDataDto = { newSensorDataDto ->
                    sensorDataFlow.tryEmit(newSensorDataDto.toDomain())
                }),
                topic = topic,
                scope = appScope,
                socketFactory = TaggingSocketFactory()
            )
            handlersByDevice[deviceUuid] = handler
            heartbeatsByDevice.put(deviceUuid, startInterestHeartbeat(mqttClient, deviceUuid))?.cancel()
            Outcome.Ok(sensorDataFlow.asSharedFlow())
        } catch (e: MqttException) {
            Outcome.Err(ConnectionError.MqttBrokerUnreachable(host = brokerUrl, cause = e.message))
        } catch (e: Exception) {
            Outcome.Err(ConnectionError.Unknown)
        }
    }

    // The server only re-publishes a device's sensor data while someone says they are
    // listening (ADR 0014). Heartbeat failures are ignored: the server's interest expires and,
    // at worst, the next one renews it.
    private fun startInterestHeartbeat(mqttClient: MqttClient, deviceUuid: String): Job =
        appScope.launch(Dispatchers.IO) {
            val topic = MqttTopics.sensorInterest(deviceUuid)
            while (isActive) {
                runCatching {
                    if (mqttClient.isConnected) {
                        mqttClient.publish(topic, MqttMessage(ByteArray(0)).apply { qos = 0; isRetained = false })
                    }
                }
                delay(MqttTopics.SENSOR_INTEREST_HEARTBEAT_MS)
            }
        }

    override suspend fun stopListening(deviceUuid: String?) {
        if (deviceUuid != null) {
            heartbeatsByDevice.remove(deviceUuid)?.cancel()
            handlersByDevice.remove(deviceUuid)?.disconnect()
        } else {
            heartbeatsByDevice.values.forEach { it.cancel() }
            heartbeatsByDevice.clear()
            handlersByDevice.values.forEach { it.disconnect() }
            handlersByDevice.clear()
        }
    }
}
