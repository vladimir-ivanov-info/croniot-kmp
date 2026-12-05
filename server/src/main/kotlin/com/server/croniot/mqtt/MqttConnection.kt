package com.server.croniot.mqtt

import com.server.croniot.config.Secrets
import org.eclipse.paho.client.mqttv3.MqttConnectOptions

// Opciones de conexión al broker, comunes a todos los clientes MQTT del servidor. Si hay usuario
// y contraseña (CRONIOT_MQTT_USERNAME / CRONIOT_MQTT_PASSWORD) se envían; si no, la conexión es
// anónima, que es lo que acepta Mosquitto con MQTT_AUTH_MODE=open o mixed.
object MqttConnection {
    fun options(
        secrets: Secrets = Global.secrets,
        automaticReconnect: Boolean = false,
    ): MqttConnectOptions = MqttConnectOptions().apply {
        isAutomaticReconnect = automaticReconnect
        val user = secrets.mqttUsername
        val password = secrets.mqttPassword
        if (!user.isNullOrBlank() && !password.isNullOrBlank()) {
            userName = user
            this.password = password.toCharArray()
        }
    }
}
