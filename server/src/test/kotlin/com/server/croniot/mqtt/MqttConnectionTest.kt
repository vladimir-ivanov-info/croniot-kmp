package com.server.croniot.mqtt

import com.server.croniot.testsupport.Fixtures
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MqttConnectionTest {

    @Test
    fun `WHEN the server has MQTT credentials THEN they are sent to the broker`() {
        val options = MqttConnection.options(
            Fixtures.secrets().copy(mqttUsername = "croniot-server", mqttPassword = "s3cret"),
        )

        assertEquals("croniot-server", options.userName)
        assertEquals("s3cret", String(options.password))
    }

    @Test
    fun `WHEN there are no credentials THEN the connection is anonymous`() {
        val options = MqttConnection.options(Fixtures.secrets())

        assertNull(options.userName)
        assertNull(options.password)
    }

    @Test
    fun `WHEN the password is blank THEN no half-configured login is sent`() {
        val options = MqttConnection.options(
            Fixtures.secrets().copy(mqttUsername = "croniot-server", mqttPassword = " "),
        )

        assertNull(options.userName)
    }

    @Test
    fun `WHEN automatic reconnect is requested THEN it is enabled`() {
        assertTrue(MqttConnection.options(Fixtures.secrets(), automaticReconnect = true).isAutomaticReconnect)
    }
}
