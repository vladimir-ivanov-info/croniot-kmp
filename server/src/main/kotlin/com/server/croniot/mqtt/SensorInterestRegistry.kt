package com.server.croniot.mqtt

import java.util.concurrent.ConcurrentHashMap

// Which devices have at least one app watching their live sensor data (ADR 0014).
//
// Apps publish a heartbeat on MqttTopics.sensorInterest(uuid) while they listen to a device;
// every heartbeat renews that device's interest for [ttlMs]. When the last app goes away
// (closed, crashed, no network) the heartbeats stop and the interest expires by itself.
//
// Failure mode is always "forward": while the presence channel is not trustworthy (the server
// just started, or its MQTT connection to the broker dropped and has not been up for a full
// [ttlMs] yet) [isWanted] answers true for every device, so a failure here costs bandwidth,
// never live data.
class SensorInterestRegistry(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lastSeen = ConcurrentHashMap<String, Long>()

    // Until this instant everything is forwarded: heartbeats sent while we were not
    // listening were lost, so apps need one full interval to be seen again.
    @Volatile private var failOpenUntil: Long = clock() + ttlMs
    @Volatile private var connected = false

    fun touch(deviceUuid: String) {
        lastSeen[deviceUuid] = clock()
    }

    fun onConnected() {
        connected = true
        failOpenUntil = clock() + ttlMs
    }

    fun onDisconnected() {
        connected = false
    }

    fun isWanted(deviceUuid: String): Boolean {
        val now = clock()
        if (!connected || now < failOpenUntil) return true
        val seen = lastSeen[deviceUuid] ?: return false
        if (now - seen <= ttlMs) return true
        lastSeen.remove(deviceUuid, seen)
        return false
    }

    companion object {
        // Apps send a heartbeat every 15 s (RemoteSensorDataSourceImpl): 3 missed ones.
        const val DEFAULT_TTL_MS = 45_000L

        const val TOPIC_FILTER = "/app_to_server/+/sensor_interest"
        private const val PREFIX = "/app_to_server/"
        private const val SUFFIX = "/sensor_interest"

        fun deviceUuidFromTopic(topic: String): String? {
            if (!topic.startsWith(PREFIX) || !topic.endsWith(SUFFIX)) return null
            val uuid = topic.removePrefix(PREFIX).removeSuffix(SUFFIX)
            return uuid.takeIf { it.isNotBlank() && '/' !in it }
        }
    }
}
