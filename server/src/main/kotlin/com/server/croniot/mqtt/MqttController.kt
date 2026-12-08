package com.server.croniot.mqtt

import Global
import MqttHandler
import com.server.croniot.data.mappers.toDto
import com.server.croniot.di.DI
import com.server.croniot.services.LogStream
import croniot.messages.MessageFactory
import croniot.messages.MessageTask
import croniot.models.MqttTopics
import croniot.models.Task
import croniot.models.dto.SensorDataDto
import croniot.models.dto.TaskStateInfoDto
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttException
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence

// Plan §5 point 3's ack shape - `{"stream":"logs"|"events"|"data",
// "upToSeq":N}` - minus `bootId`/`batchId`, which Uplink::onAck() on the
// device doesn't need (see croniot-iot's Uplink.h).
@Serializable
private data class AckPayload(val stream: String, val upToSeq: Long)

object MqttController {

    private val logger = KotlinLogging.logger {}

    private const val LOG_TOPIC_PREFIX = "/iot_to_server/logs/"
    private const val EVENT_TOPIC_PREFIX = "/iot_to_server/events/"
    private const val SENSOR_BATCH_TOPIC_PREFIX = "/iot_to_server/sensor_batch/"
    private const val STATUS_TOPIC_PREFIX = "/iot_to_server/status/"
    private const val TASK_PROGRESS_TOPIC_PREFIX = "/iot_to_server/task_progress_update/"

    private val exceptionHandler = CoroutineExceptionHandler { context, throwable ->
        logger.error(throwable) { "Uncaught exception in MqttController scope (context=$context)" }
    }

    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    private val deviceMqttClient: MqttClient = MqttClient(
        Global.secrets.mqttBrokerUrl,
        Global.secrets.mqttClientId + Global.generateUniqueString(8),
        MemoryPersistence(),
    )

    // Paho's default (10 QoS 1/2 publishes in flight) is too low for this client even though
    // every publish waits for its ack under clientLock: Paho frees the slot on its callback
    // thread, after waking the publisher, so with the CPU saturated the count lags behind and
    // publish() throws "Too many publishes in progress (32202)". Seen in deploy/loadtest with
    // 2000 boards on 1 vCPU: ~800 acks and ~1800 live readings lost in a reconnect burst.
    // Everything else keeps Paho's defaults (the same as the old no-arg connect()).
    private const val PUBLISHER_MAX_INFLIGHT = 1000

    private fun publisherConnectOptions() = MqttConnectOptions().apply { maxInflight = PUBLISHER_MAX_INFLIGHT }

    private val clientLock = Mutex()
    private val deviceClients = mutableListOf<MqttClient>()

    fun shutdown() {
        scope.cancel()
    }

    private var started = false

    // Connects to the MQTT broker and resolves the real Dagger DI graph (Postgres included via
    // deviceRepository()) — deliberately NOT run from object init / a Kotlin `init {}` block, since
    // Kotlin `object`s initialize eagerly on first reference (including from `mockkObject()` in
    // tests), which would otherwise force real network/DB I/O just from referencing this singleton.
    // Call explicitly from real app startup (see Main.kt).
    fun start() {
        if (started) return
        started = true

        deviceMqttClient.setCallback(object : MqttCallback {
            override fun connectionLost(cause: Throwable?) {
                logger.warn { "MQTT connection lost: ${cause?.message}" }
                scope.launch {
                    while (!deviceMqttClient.isConnected) {
                        try {
                            logger.info { "Attempting MQTT reconnection..." }
                            deviceMqttClient.connect(publisherConnectOptions())
                            logger.info { "MQTT reconnected to broker" }
                        } catch (e: MqttException) {
                            logger.warn { "MQTT reconnection failed: ${e.message}. Retrying in 5s..." }
                            delay(5000)
                        }
                    }
                }
            }

            override fun messageArrived(topic: String?, message: MqttMessage?) {}

            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
        })

        deviceMqttClient.connect(publisherConnectOptions())

        initTaskProgressController()
        initDeviceLogController()
        initSensorBatchController()
        initDeviceStatusController()
    }

    // Plan §12.4 PR11 / §5: a single wildcard subscription per stream
    // ("una sola suscripción con comodín", not one MqttClient per device)
    // - the concrete device UUID
    // is parsed out of each message's own resolved topic instead of
    // being baked into a per-device client. Binary-safe (BinaryMqttSubscriber,
    // not the shared MqttHandler) since the payload is CBOR, not JSON.
    private fun initDeviceLogController() {
        val deviceLogService = DI.appComponent.deviceLogService()
        val logProcessor = MqttDataProcessorDeviceLog(LOG_TOPIC_PREFIX, deviceLogService)
        val eventProcessor = MqttDataProcessorDeviceLog(EVENT_TOPIC_PREFIX, deviceLogService)

        val logClient = MqttClient(
            Global.secrets.mqttBrokerUrl,
            Global.secrets.mqttClientId + Global.generateUniqueString(8),
            MemoryPersistence(),
        )
        synchronized(deviceClients) { deviceClients.add(logClient) }
        BinaryMqttSubscriber(logClient, "$LOG_TOPIC_PREFIX+", qos = 1, scope = scope) { topic, payload ->
            logProcessor.process(topic, payload)
        }

        val eventClient = MqttClient(
            Global.secrets.mqttBrokerUrl,
            Global.secrets.mqttClientId + Global.generateUniqueString(8),
            MemoryPersistence(),
        )
        synchronized(deviceClients) { deviceClients.add(eventClient) }
        BinaryMqttSubscriber(eventClient, "$EVENT_TOPIC_PREFIX+", qos = 1, scope = scope) { topic, payload ->
            eventProcessor.process(topic, payload)
        }
    }

    // Plan §7.4/§12.6 PR19: same wildcard-subscription shape as
    // initDeviceLogController() above, for the Data stream's batched
    // sensor readings - a separate CommChannel/topic/decoder/service
    // from logs/events (different payload shape entirely), but the
    // exact same "one wildcard MqttClient, ack after commit" pattern.
    private fun initSensorBatchController() {
        val sensorBatchService = DI.appComponent.sensorBatchService()
        val processor = MqttDataProcessorSensorBatch(SENSOR_BATCH_TOPIC_PREFIX, sensorBatchService)

        val sensorBatchClient = MqttClient(
            Global.secrets.mqttBrokerUrl,
            Global.secrets.mqttClientId + Global.generateUniqueString(8),
            MemoryPersistence(),
        )
        synchronized(deviceClients) { deviceClients.add(sensorBatchClient) }
        BinaryMqttSubscriber(
            sensorBatchClient,
            "$SENSOR_BATCH_TOPIC_PREFIX+",
            qos = 1,
            scope = scope
        ) { topic, payload ->
            processor.process(topic, payload)
        }
    }

    // Presence (online/offline) of every device, for the admin device page.
    // The status topic is retained, so subscribing also delivers each
    // device's current state right away, which is what syncs device_status
    // after a server restart.
    private fun initDeviceStatusController() {
        val deviceStatusService = DI.appComponent.deviceStatusService()
        val statusClient = MqttClient(
            Global.secrets.mqttBrokerUrl,
            Global.secrets.mqttClientId + Global.generateUniqueString(8),
            MemoryPersistence(),
        )
        synchronized(deviceClients) { deviceClients.add(statusClient) }
        BinaryMqttSubscriber(statusClient, "$STATUS_TOPIC_PREFIX+", qos = 1, scope = scope) { topic, payload ->
            deviceStatusService.onStatusMessage(
                topic.removePrefix(STATUS_TOPIC_PREFIX),
                String(payload, Charsets.UTF_8)
            )
        }
    }

    // Application-level ack (plan §5 point 3), published only after the
    // batch has actually committed to Postgres (DeviceLogService.
    // ingestBatch() already returned by the time this is called) - never
    // the MQTT PUBACK, which the device's own Uplink deliberately
    // ignores for exactly this reason (see croniot-iot's Uplink.cpp).
    suspend fun sendLogAck(deviceUuid: String, stream: LogStream, upToSeq: Long) {
        clientLock.withLock {
            val topic = "/server/$deviceUuid/ack"
            val json = MessageFactory.toJson(AckPayload(stream.ackName, upToSeq))
            val message = MqttMessage(json.toByteArray()).apply {
                qos = 1
                isRetained = false
            }
            deviceMqttClient.publish(topic, message)
        }
    }

    // Task progress of every device, one wildcard subscription (same shape as the other
    // streams): a device registered while the server is running needs no extra step.
    // QoS and JSON string payloads are what MqttHandler used for this stream.
    private fun initTaskProgressController() {
        val taskController = DI.appComponent.taskController()
        val progressClient = MqttClient(
            Global.secrets.mqttBrokerUrl,
            Global.secrets.mqttClientId + Global.generateUniqueString(8),
            MemoryPersistence(),
        )
        synchronized(deviceClients) { deviceClients.add(progressClient) }
        BinaryMqttSubscriber(
            progressClient,
            "$TASK_PROGRESS_TOPIC_PREFIX+",
            qos = MqttHandler.DEFAULT_QOS,
            scope = scope,
        ) { topic, payload ->
            val deviceUuid = topic.removePrefix(TASK_PROGRESS_TOPIC_PREFIX)
            MqttDataProcessorTaskProgress(deviceUuid, taskController)
                .process(topic, String(payload, Charsets.UTF_8))
        }
    }

    suspend fun sendTaskToDevice(deviceUuid: String, task: Task) {
        val t0 = System.nanoTime()
        clientLock.withLock {
            val waitMs = (System.nanoTime() - t0) / 1_000_000
            val topic = "/server/$deviceUuid/task_type/${task.taskTypeUid}"

            val parametersValuesMap = mutableMapOf<Long, String>()
            for (parameter in task.parametersValues) {
                parametersValuesMap.put(parameter.key.uid, parameter.value)
            }

            val messageTask = MessageTask(task.taskTypeUid, parametersValuesMap, task.uid)

            val json = MessageFactory.toJson(messageTask)
            val message = MqttMessage(json.toByteArray())
            message.qos = 2
            message.isRetained = false
            // measure("### sendTaskToDevice publish") {
            deviceMqttClient.publish(topic, message)
            // }
            logger.debug { "sendTaskToDevice lockWait=${waitMs}ms" }
        }
    }

    suspend fun sendNewTask(deviceUuid: String, task: Task) {
        val t0 = System.nanoTime()
        clientLock.withLock {
            val waitMs = (System.nanoTime() - t0) / 1_000_000
            val topic = MqttTopics.newTasks(deviceUuid)
            val taskDto = task.toDto()
            val json = MessageFactory.toJson(taskDto)

            val message = MqttMessage(json.toByteArray())
            message.qos = 2
            message.isRetained = false
            // measure("### sendNewTask publish") {
            deviceMqttClient.publish(topic, message)
            // }
            logger.debug { "sendNewTask lockWait=${waitMs}ms" }
        }
    }

    suspend fun sendSensorData(sensorDataDto: SensorDataDto) {
        val t0 = System.nanoTime()
        clientLock.withLock {
            val waitMs = (System.nanoTime() - t0) / 1_000_000
            val topic = MqttTopics.sensorData(sensorDataDto.deviceUuid)
            val json = MessageFactory.toJson(sensorDataDto)

            val message = MqttMessage(json.toByteArray())
            message.qos = 2
            message.isRetained = false
            // measure("### sendSensorData publish") {
            deviceMqttClient.publish(topic, message)
            // }
            // println("### sendSensorData lockWait=${waitMs}ms")
        }
    }

    suspend fun sendNewTaskStateInfo(
        deviceUuid: String,
        taskTypeUid: Long,
        taskUid: Long,
        payload: TaskStateInfoDto
    ) {
        val t0 = System.nanoTime()
        clientLock.withLock {
            val waitMs = (System.nanoTime() - t0) / 1_000_000
            val topic = MqttTopics.taskProgress(deviceUuid, taskTypeUid, taskUid)

            val json = MessageFactory.toJson(payload)
            val message = MqttMessage(json.toByteArray()).apply {
                qos = 2
                isRetained = false
            }

            // measure("### sendNewTaskStateInfo publish") {
            deviceMqttClient.publish(topic, message)
            // }
            // println("### sendNewTaskStateInfo lockWait=${waitMs}ms")
            // println("[RTT] sendNewTaskStateInfo published to: $topic (${json.length} bytes)")
        }
    }

    suspend fun requestTaskStateInfoSync(deviceUuid: String, taskTypeId: Long) {
        clientLock.withLock {
            val topic = "/server/$deviceUuid/task_state_info_sync/$taskTypeId"
            val json = MessageFactory.toJson(taskTypeId)
            val message = MqttMessage(json.toByteArray())
            message.qos = 2
            message.isRetained = false
            deviceMqttClient.publish(topic, message)
        }
    }

    suspend fun broadcastFeatureFlagUpdate(flag: croniot.models.dto.FeatureFlagDto) {
        clientLock.withLock {
            val topic = MqttTopics.featureFlagUpdate(flag.name)
            val json = MessageFactory.toJson(flag)
            val message = MqttMessage(json.toByteArray()).apply {
                qos = 1
                isRetained = true
            }
            deviceMqttClient.publish(topic, message)
        }
    }

    // Plan §11.5/PR15: retained so a device picks up the latest config
    // the moment it (re)connects, even if it was offline when this was
    // published - the device applies it via croniot-iot's
    // Log::applyRemoteConfig() and confirms with its own
    // log_config_applied event (a separate signal from this publish
    // succeeding; MQTT delivery isn't confirmation of anything beyond
    // "the broker has it", same distinction as every other retained/ack
    // path in this controller).
    // Retained for the same reason as publishLogConfig below: a device that
    // is offline gets the request as soon as it reconnects. An empty
    // payload removes the retained message, which cancels the request.
    suspend fun publishOtaRequest(deviceUuid: String, manifestJson: String) {
        clientLock.withLock {
            val message = MqttMessage(manifestJson.toByteArray()).apply {
                qos = 1
                isRetained = true
            }
            deviceMqttClient.publish(MqttTopics.otaRequest(deviceUuid), message)
        }
    }

    suspend fun publishLogConfig(deviceUuid: String, configJson: String) {
        clientLock.withLock {
            val topic = "/server/$deviceUuid/log_config"
            val message = MqttMessage(configJson.toByteArray()).apply {
                qos = 1
                isRetained = true
            }
            deviceMqttClient.publish(topic, message)
        }
    }
}
