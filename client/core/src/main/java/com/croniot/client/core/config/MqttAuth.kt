package com.croniot.client.core.config

// Credenciales de la app en Mosquitto (usuario `croniot-app`, solo lectura; ver
// deploy/mosquitto/acl.users). MyApp las rellena al arrancar desde BuildConfig, que a su vez las
// toma de CRONIOT_MQTT_APP_USERNAME / CRONIOT_MQTT_APP_PASSWORD (entorno o local.properties, nunca
// de git). Sin contraseña la app conecta de forma anónima, que solo sirve con MQTT_AUTH_MODE open
// o mixed.
object MqttAuth {
    @Volatile
    var userName: String? = null

    @Volatile
    var password: String? = null

    fun configure(userName: String?, password: String?) {
        this.userName = userName?.takeIf { it.isNotBlank() }
        this.password = password?.takeIf { it.isNotBlank() }
    }
}
