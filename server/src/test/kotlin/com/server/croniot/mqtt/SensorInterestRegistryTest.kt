package com.server.croniot.mqtt

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SensorInterestRegistryTest {

    private var now = 1_000_000L
    private val registry = SensorInterestRegistry(ttlMs = 45_000, clock = { now })

    // Connected and past the start-up grace period: the gate is in effect.
    private fun trusted() {
        registry.onConnected()
        now += 45_001
    }

    @Test
    fun `WHEN the server just started THEN every device is wanted`() {
        registry.onConnected()
        assertTrue(registry.isWanted("a"))
    }

    @Test
    fun `WHEN the presence subscription is down THEN every device is wanted`() {
        trusted()
        registry.onDisconnected()
        assertTrue(registry.isWanted("a"))
    }

    @Test
    fun `WHEN the subscription comes back THEN the grace period starts again`() {
        trusted()
        registry.onDisconnected()
        registry.onConnected()
        assertTrue(registry.isWanted("a"))
        now += 45_001
        assertFalse(registry.isWanted("a"))
    }

    @Test
    fun `WHEN nobody announced a device THEN it is not wanted`() {
        trusted()
        assertFalse(registry.isWanted("a"))
    }

    @Test
    fun `WHEN an app sent a heartbeat THEN only that device is wanted until the ttl passes`() {
        trusted()
        registry.touch("a")
        assertTrue(registry.isWanted("a"))
        assertFalse(registry.isWanted("b"))
        now += 45_000
        assertTrue(registry.isWanted("a"))
        now += 1
        assertFalse(registry.isWanted("a"))
    }

    @Test
    fun `WHEN heartbeats keep arriving THEN the device stays wanted`() {
        trusted()
        repeat(5) {
            registry.touch("a")
            now += 15_000
            assertTrue(registry.isWanted("a"))
        }
    }

    @Test
    fun `WHEN the topic is an interest topic THEN the uuid is extracted`() {
        assertEquals("dev-1", SensorInterestRegistry.deviceUuidFromTopic("/app_to_server/dev-1/sensor_interest"))
        assertNull(SensorInterestRegistry.deviceUuidFromTopic("/app_to_server//sensor_interest"))
        assertNull(SensorInterestRegistry.deviceUuidFromTopic("/app_to_server/a/b/sensor_interest"))
        assertNull(SensorInterestRegistry.deviceUuidFromTopic("/dev-1/sensor_data"))
    }
}
