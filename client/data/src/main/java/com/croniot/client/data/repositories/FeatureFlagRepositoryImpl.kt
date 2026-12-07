package com.croniot.client.data.repositories

import MqttHandler
import Outcome
import com.croniot.client.core.config.MqttAuth
import com.croniot.client.core.config.ServerConfig
import com.croniot.client.core.util.StringUtil.generateUniqueString
import com.croniot.client.data.source.local.FeatureFlagLocalDatasource
import com.croniot.client.data.source.remote.http.FeatureFlagApi
import com.croniot.client.data.source.remote.http.HostHolder
import com.croniot.client.data.source.remote.mqtt.MqttDataProcessorFeatureFlag
import com.croniot.client.data.util.TaggingSocketFactory
import com.croniot.client.domain.models.FeatureFlagError
import com.croniot.client.domain.repositories.FeatureFlagRepository
import croniot.models.MqttTopics
import croniot.models.dto.FeatureFlagDto
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.MqttClient
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

class FeatureFlagRepositoryImpl(
    private val api: FeatureFlagApi,
    private val localDatasource: FeatureFlagLocalDatasource,
    private val hostHolder: HostHolder,
    private val appScope: CoroutineScope,
) : FeatureFlagRepository {

    private val flagCache = ConcurrentHashMap<String, Boolean>()
    private var mqttHandler: MqttHandler? = null

    override suspend fun fetchAndCache(): Outcome<Unit, FeatureFlagError> {
        return try {
            val flags = api.fetchAll()
            localDatasource.saveFlags(flags)
            flags.forEach { flagCache[it.name] = it.enabled }
            Outcome.Ok(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpRequestTimeoutException) {
            Outcome.Err(FeatureFlagError.Network)
        } catch (e: ConnectTimeoutException) {
            Outcome.Err(FeatureFlagError.Network)
        } catch (e: SocketTimeoutException) {
            Outcome.Err(FeatureFlagError.Network)
        } catch (e: IOException) {
            Outcome.Err(FeatureFlagError.Network)
        } catch (e: Exception) {
            Outcome.Err(FeatureFlagError.Unknown)
        }
    }

    override fun observeFlags(): Flow<List<FeatureFlagDto>> =
        localDatasource.observeFlags().onEach { flags ->
            flags.forEach { flagCache[it.name] = it.enabled }
        }

    override fun isEnabled(name: String): Boolean = flagCache[name] ?: false

    override fun startMqttListener() {
        appScope.launch(Dispatchers.IO) {
            mqttHandler?.disconnect()

            // Same host as the HTTP client (HostHolder), so the two can never point at different servers.
            val brokerUrl = "tcp://${hostHolder.host}:${ServerConfig.MQTT_PORT}"
            val clientId = ServerConfig.mqttClientId + "FF" + generateUniqueString(8)
            val mqttClient = MqttClient(brokerUrl, clientId, null)

            mqttHandler = MqttHandler(
                mqttClient = mqttClient,
                mqttDataProcessor = MqttDataProcessorFeatureFlag { flag ->
                    flagCache[flag.name] = flag.enabled
                    appScope.launch {
                        localDatasource.updateFlag(flag.name, flag.enabled)
                    }
                },
                topic = MqttTopics.FEATURE_FLAG_UPDATES_WILDCARD,
                scope = appScope,
                socketFactory = TaggingSocketFactory(),
                userName = MqttAuth.userName,
                password = MqttAuth.password,
            )
        }
    }
}
