package com.server.croniot.services

import com.server.croniot.application.ApplicationScope
import com.server.croniot.data.db.daos.DeviceStatusDao
import com.server.croniot.data.db.daos.PendingTask
import com.server.croniot.data.mappers.toDto
import com.server.croniot.data.repositories.TaskRepository
import com.server.croniot.mqtt.MqttController
import croniot.models.TaskState
import croniot.models.TaskStateInfo
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

// Defaults chosen for a watering system: long enough to ride out a WiFi
// blink or a restart, short enough that an order never runs hours late.
// Each one can be overridden with an environment variable.
data class TaskDeliveryPolicy(
    /** How long a task waits for its device before it ends as EXPIRED. */
    val ttl: Duration = 15.minutes,
    /** How often a pending task is published again while its device is online. */
    val retryEvery: Duration = 30.seconds,
    /**
     * Wait after `online` before resending: on boot the device announces itself before it
     * subscribes to its task topics (croniot-iot CommonSetup), and a publish before that is lost.
     */
    val onlineResendDelay: Duration = 5.seconds,
) {
    companion object {
        fun fromEnvironment(env: Map<String, String> = System.getenv()): TaskDeliveryPolicy {
            val defaults = TaskDeliveryPolicy()
            fun positive(name: String) = env[name]?.toLongOrNull()?.takeIf { it > 0 }
            return TaskDeliveryPolicy(
                ttl = positive("CRONIOT_TASK_TTL_MINUTES")?.minutes ?: defaults.ttl,
                retryEvery = positive("CRONIOT_TASK_RETRY_SECONDS")?.seconds ?: defaults.retryEvery,
                onlineResendDelay = positive("CRONIOT_TASK_ONLINE_RESEND_DELAY_SECONDS")?.seconds
                    ?: defaults.onlineResendDelay,
            )
        }
    }
}

// The persistent task queue (ADR 0016). A task is pending from the moment
// the app creates it until the device reports any state for it
// (TaskController marks it delivered). While pending, it is published:
// - right away when it is created (whatever device_status says, which may be stale);
// - when the device announces `online` on /iot_to_server/status/<uuid>;
// - every `retryEvery` while the device is online.
// The device ignores a taskUid it already accepted (croniot-iot TaskDedup),
// so a resend never runs a task twice. Past `expiresAt` the task leaves the
// queue as EXPIRED, which is stored and forwarded to the app.
@Singleton
class TaskDeliveryService(
    private val taskRepository: TaskRepository,
    private val deviceStatusDao: DeviceStatusDao,
    private val applicationScope: ApplicationScope,
    private val policy: TaskDeliveryPolicy,
    private val clock: Clock,
) {
    @Inject constructor(
        taskRepository: TaskRepository,
        deviceStatusDao: DeviceStatusDao,
        applicationScope: ApplicationScope,
    ) : this(taskRepository, deviceStatusDao, applicationScope, TaskDeliveryPolicy.fromEnvironment(), Clock.systemUTC())

    private val logger = KotlinLogging.logger {}

    private fun now(): OffsetDateTime = OffsetDateTime.now(clock)

    fun expiresAt(): OffsetDateTime = now().plus(policy.ttl.toJavaDuration())

    /** What device_status last said. Unknown (never reported) counts as offline. */
    fun isOnline(deviceId: Long): Boolean = deviceStatusDao.get(deviceId)?.online == true

    /** Publishes the tasks to their device and records when. */
    suspend fun send(pending: List<PendingTask>) {
        if (pending.isEmpty()) return
        val sent = mutableListOf<Long>()
        for (p in pending) {
            runCatching { MqttController.sendTaskToDevice(p.deviceUuid, p.task) }
                .onSuccess { sent += p.taskId }
                .onFailure { logger.warn(it) { "Could not publish task ${p.task.uid} to ${p.deviceUuid}" } }
        }
        taskRepository.markSent(sent, now())
    }

    fun onDeviceOnline(deviceUuid: String) {
        applicationScope.launch {
            delay(policy.onlineResendDelay)
            runCatching { resendPending(deviceUuid) }
                .onFailure { logger.warn(it) { "Could not resend pending tasks to $deviceUuid" } }
        }
    }

    suspend fun resendPending(deviceUuid: String): Int {
        val pending = taskRepository.pendingTasks(deviceUuid, now())
        if (pending.isNotEmpty()) {
            logger.info { "Device $deviceUuid is online: sending ${pending.size} pending task(s)" }
            send(pending)
        }
        return pending.size
    }

    /** One pass of the periodic job: expire what is due, then resend what is still pending. */
    suspend fun runOnce() {
        expireDue()
        val retry = taskRepository.pendingTasksToRetry(now().minus(policy.retryEvery.toJavaDuration()), now())
        if (retry.isNotEmpty()) {
            logger.debug { "Resending ${retry.size} pending task(s) to online devices" }
            send(retry)
        }
    }

    suspend fun expireDue(): List<PendingTask> {
        val expired = taskRepository.expirePending(now())
        for (p in expired) {
            val info = TaskStateInfo(
                taskUid = p.task.uid,
                dateTime = ZonedDateTime.now(clock),
                state = TaskState.EXPIRED.name,
                progress = 0.0,
                errorMessage = "The device did not receive the task before it expired",
            )
            taskRepository.createTaskState(info, p.taskId)
            logger.info { "Task ${p.task.uid} (type ${p.task.taskTypeUid}) of ${p.deviceUuid} expired undelivered" }
            runCatching {
                MqttController.sendNewTaskStateInfo(p.deviceUuid, p.task.taskTypeUid, p.task.uid, info.toDto())
            }.onFailure { logger.warn(it) { "Could not forward EXPIRED of task ${p.task.uid} to the app" } }
        }
        return expired
    }

    fun schedule(scope: ApplicationScope, every: Duration = 10.seconds) {
        scope.launch {
            while (isActive) {
                runCatching { runOnce() }.onFailure { logger.warn(it) { "Task delivery run failed" } }
                delay(every)
            }
        }
    }
}
