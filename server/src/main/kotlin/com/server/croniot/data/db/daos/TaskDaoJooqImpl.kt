package com.server.croniot.data.db.daos

import com.server.croniot.jooq.sequences.TASK_UID_SEQ
import com.server.croniot.jooq.tables.Device.Companion.DEVICE
import com.server.croniot.jooq.tables.DeviceStatus.Companion.DEVICE_STATUS
import com.server.croniot.jooq.tables.ParameterTask.Companion.PARAMETER_TASK
import com.server.croniot.jooq.tables.Task.Companion.TASK
import com.server.croniot.jooq.tables.TaskParameterValue.Companion.TASK_PARAMETER_VALUE
import com.server.croniot.jooq.tables.TaskStateInfo.Companion.TASK_STATE_INFO
import com.server.croniot.jooq.tables.TaskType.Companion.TASK_TYPE
import croniot.models.ParameterTask
import croniot.models.Task
import croniot.models.TaskStateInfo
import croniot.models.dto.TaskStateInfoHistoryEntryDto
import org.jooq.DSLContext
import org.jooq.impl.DSL.*
import java.time.OffsetDateTime
import java.time.ZoneId
import javax.inject.Inject

class TaskDaoJooqImpl @Inject constructor(
    private val dsl: DSLContext,
) : TaskDao {

    override fun nextUid(): Long = dsl.nextval(TASK_UID_SEQ)

    override fun insert(task: Task, taskTypeId: Long, expiresAt: OffsetDateTime?): Long = dsl.transactionResult { cfg ->
        val tx = using(cfg)

        val taskId = tx.insertInto(TASK)
            .set(TASK.UID, task.uid)
            .set(TASK.TASK_TYPE, taskTypeId)
            .set(TASK.PENDING_DELIVERY, expiresAt != null)
            .set(TASK.EXPIRES_AT, expiresAt)
            .returning(TASK.ID)
            .fetchOne()!!
            .get(TASK.ID)!!

        if (task.parametersValues.isNotEmpty()) {
            // The domain ParameterTask only carries the uid the device declared.
            val parameterIdByUid: Map<Long?, Long?> = tx
                .select(PARAMETER_TASK.UID, PARAMETER_TASK.ID)
                .from(PARAMETER_TASK)
                .where(PARAMETER_TASK.TASK_TYPE.eq(taskTypeId))
                .fetch()
                .associate { it.get(PARAMETER_TASK.UID) to it.get(PARAMETER_TASK.ID) }

            for ((parameter, value) in task.parametersValues) {
                val parameterId = parameterIdByUid[parameter.uid] ?: continue
                tx.insertInto(TASK_PARAMETER_VALUE)
                    .set(TASK_PARAMETER_VALUE.ID_TASK, taskId)
                    .set(TASK_PARAMETER_VALUE.ID_PARAMETER, parameterId)
                    .set(TASK_PARAMETER_VALUE.VALUE, value)
                    .execute()
            }
        }

        taskId
    }

    override fun markDelivered(taskId: Long): Boolean =
        dsl.update(TASK)
            .set(TASK.PENDING_DELIVERY, false)
            .where(TASK.ID.eq(taskId))
            .and(TASK.PENDING_DELIVERY.isTrue)
            .execute() > 0

    override fun markSent(taskIds: Collection<Long>, at: OffsetDateTime) {
        if (taskIds.isEmpty()) return
        dsl.update(TASK)
            .set(TASK.LAST_SENT_AT, at)
            .where(TASK.ID.`in`(taskIds))
            .execute()
    }

    override fun pendingTasks(deviceUuid: String, now: OffsetDateTime): List<PendingTask> =
        pending(DEVICE.UUID.eq(deviceUuid).and(TASK.EXPIRES_AT.gt(now)))

    override fun pendingTasksToRetry(sentBefore: OffsetDateTime, now: OffsetDateTime): List<PendingTask> =
        pending(
            TASK.EXPIRES_AT.gt(now)
                .and(TASK.LAST_SENT_AT.isNull.or(TASK.LAST_SENT_AT.lt(sentBefore)))
                .and(
                    exists(
                        selectOne().from(DEVICE_STATUS)
                            .where(DEVICE_STATUS.DEVICE.eq(DEVICE.ID))
                            .and(DEVICE_STATUS.ONLINE.isTrue),
                    ),
                ),
        )

    override fun expirePending(now: OffsetDateTime): List<PendingTask> = dsl.transactionResult { cfg ->
        val tx = using(cfg)
        // Locked and skipped by a concurrent run (two servers, or a slow tick), so each task
        // expires once.
        val expired = pending(TASK.EXPIRES_AT.le(now), tx, lock = true)
        if (expired.isNotEmpty()) {
            tx.update(TASK)
                .set(TASK.PENDING_DELIVERY, false)
                .where(TASK.ID.`in`(expired.map { it.taskId }))
                .and(TASK.PENDING_DELIVERY.isTrue)
                .execute()
        }
        expired
    }

    // Pending tasks matching [condition] (on TASK and DEVICE), oldest first, with their parameters.
    private fun pending(condition: org.jooq.Condition, ctx: DSLContext = dsl, lock: Boolean = false): List<PendingTask> {
        val query = ctx.select(TASK.ID, TASK.UID, TASK_TYPE.UID, DEVICE.UUID)
            .from(TASK)
            .join(TASK_TYPE).on(TASK.TASK_TYPE.eq(TASK_TYPE.ID))
            .join(DEVICE).on(TASK_TYPE.DEVICE.eq(DEVICE.ID))
            .where(TASK.PENDING_DELIVERY.isTrue)
            .and(condition)
            .orderBy(TASK.ID)
        val rows = if (lock) query.forUpdate().of(TASK).skipLocked().fetch() else query.fetch()
        return rows.mapNotNull { r ->
            val deviceUuid = r.get(DEVICE.UUID) ?: return@mapNotNull null
            val task = get(deviceUuid, r.get(TASK_TYPE.UID)!!, r.get(TASK.UID)!!) ?: return@mapNotNull null
            PendingTask(taskId = r.get(TASK.ID)!!, deviceUuid = deviceUuid, task = task)
        }
    }

    override fun getId(deviceUuid: String, taskTypeUid: Long, taskUid: Long): Long? =
        dsl
            .select(TASK.ID)
            .from(TASK)
            .join(TASK_TYPE).on(TASK.TASK_TYPE.eq(TASK_TYPE.ID))
            .join(DEVICE).on(TASK_TYPE.DEVICE.eq(DEVICE.ID))
            .where(DEVICE.UUID.eq(deviceUuid))
            .and(TASK_TYPE.UID.eq(taskTypeUid))
            .and(TASK.UID.eq(taskUid))
            .fetchOne(TASK.ID)

    override fun get(deviceUuid: String, taskTypeUid: Long, taskUid: Long): Task? {
        return dsl.transactionResult { cfg ->
            val tx = using(cfg)

            val base = tx
                .select(
                    TASK.ID,
                    TASK.UID,
                    TASK.TASK_TYPE,
                    TASK_TYPE.ID,
                    TASK_TYPE.UID,
                    TASK_TYPE.NAME,
                    TASK_TYPE.DESCRIPTION,
                    TASK_TYPE.DEVICE,
                )
                .from(TASK)
                .join(TASK_TYPE).on(TASK.TASK_TYPE.eq(TASK_TYPE.ID))
                .join(DEVICE).on(TASK_TYPE.DEVICE.eq(DEVICE.ID))
                .where(DEVICE.UUID.eq(deviceUuid))
                .and(TASK_TYPE.UID.eq(taskTypeUid))
                .and(TASK.UID.eq(taskUid))
                .fetchOne()
                ?: return@transactionResult null

            val taskId: Long = base.get(TASK.ID)!!
            val taskTypeId: Long = base.get(TASK_TYPE.ID)!!

            val stateInfoRecs = tx
                .selectFrom(TASK_STATE_INFO)
                .where(TASK_STATE_INFO.TASK.eq(taskId))
                .orderBy(TASK_STATE_INFO.DATE_TIME.asc())
                .fetch()

            val paramTaskRecs = tx
                .selectFrom(PARAMETER_TASK)
                .where(PARAMETER_TASK.TASK_TYPE.eq(taskTypeId))
                .fetch()

            val paramValueRecs = tx
                .selectFrom(TASK_PARAMETER_VALUE)
                .where(TASK_PARAMETER_VALUE.ID_TASK.eq(taskId))
                .fetch()

            val paramById: MutableMap<Long, ParameterTask> = mutableMapOf()

            for (pRec in paramTaskRecs) {
                val pId = pRec.id ?: continue
                val constraints: MutableMap<String, String> = mutableMapOf()

                val p = ParameterTask(
                    uid = pRec.uid ?: 0L,
                    name = pRec.name ?: "",
                    type = pRec.type ?: "",
                    unit = pRec.unit ?: "",
                    description = pRec.description ?: "",
                    constraints = constraints,
                )
                paramById[pId] = p
            }

            val taskTypeUidFromDb = base.get(TASK_TYPE.UID) ?: 0L

            val parametersValues: MutableMap<ParameterTask, String> = mutableMapOf()

            for (vRec in paramValueRecs) {
                val pId = vRec.idParameter ?: continue
                val value = vRec.value ?: continue
                val param = paramById[pId] ?: continue
                parametersValues[param] = value
            }

            val taskUidFromDb = base.get(TASK.UID)!!
            val task = Task(
                uid = taskUidFromDb,
                parametersValues = parametersValues,
                taskTypeUid = taskTypeUidFromDb,
            )

            for (sRec in stateInfoRecs) {
                TaskStateInfo(
                    taskUid = taskUidFromDb,
                    dateTime = sRec.dateTime!!
                        .atZoneSameInstant(ZoneId.systemDefault()),
                    state = sRec.state ?: "",
                    progress = sRec.progress ?: 0.0,
                    errorMessage = sRec.errorMessage ?: "",
                )
            }

            task
        }
    }

    override fun getAll(deviceUuid: String): List<Task> {
        return dsl.transactionResult { cfg ->
            val tx = using(cfg)

            val taskRows = tx
                .select(
                    TASK.ID,
                    TASK.UID,
                    TASK_TYPE.UID
                )
                .from(TASK)
                .join(TASK_TYPE).on(TASK.TASK_TYPE.eq(TASK_TYPE.ID))
                .join(DEVICE).on(TASK_TYPE.DEVICE.eq(DEVICE.ID))
                .where(DEVICE.UUID.eq(deviceUuid))
                .fetch()

            if (taskRows.isEmpty()) return@transactionResult emptyList()

            val taskIds = taskRows.mapNotNull { it.get(TASK.ID) }
            if (taskIds.isEmpty()) return@transactionResult emptyList()

            val taskUidByTaskId: Map<Long, Long> =
                taskRows
                    .mapNotNull { r ->
                        val id = r.get(TASK.ID)
                        val uid = r.get(TASK.UID)
                        if (id != null && uid != null) id to uid else null
                    }
                    .toMap()

            val tsiRecs = tx
                .selectFrom(TASK_STATE_INFO)
                .where(TASK_STATE_INFO.TASK.`in`(taskIds))
                .orderBy(TASK_STATE_INFO.DATE_TIME.asc())
                .fetch()

            val stateInfosByTaskId: Map<Long, MutableList<TaskStateInfo>> =
                tsiRecs
                    .filter { it.task != null && it.dateTime != null }
                    .groupBy { it.task!! }
                    .mapValues { (taskId, recs) ->
                        val taskUid = taskUidByTaskId[taskId] ?: 0L

                        recs.map { rec ->
                            val zdt = rec.dateTime!!.toZonedDateTime()

                            TaskStateInfo(
                                taskUid = taskUid,
                                dateTime = zdt,
                                state = rec.state ?: "",
                                progress = rec.progress ?: 0.0,
                                errorMessage = rec.errorMessage ?: ""
                            )
                        }.toMutableList()
                    }

            taskRows.map { r ->
                val taskId = r.get(TASK.ID)!!
                val taskUid = r.get(TASK.UID)!!
                val taskTypeUid = r.get(TASK_TYPE.UID)!!
                val mostRecentStateInfo = stateInfosByTaskId[taskId]?.maxByOrNull { it.dateTime }

                Task(
                    uid = taskUid,
                    parametersValues = mutableMapOf(),
                    taskTypeUid = taskTypeUid,
                    mostRecentStateInfo = mostRecentStateInfo,
                )
            }
        }
    }

    override fun getAllStateInfoHistory(
        deviceUuid: String,
        limit: Int,
        before: java.time.OffsetDateTime?,
        beforeId: Long?,
        taskTypeUid: Long?,
    ): List<TaskStateInfoHistoryEntryDto> {
        return dsl.transactionResult { cfg ->
            val tx = using(cfg)

            var condition = DEVICE.UUID.eq(deviceUuid)
            if (taskTypeUid != null) {
                condition = condition.and(TASK_TYPE.UID.eq(taskTypeUid))
            }
            if (before != null) {
                val effectiveBeforeId = beforeId ?: Long.MAX_VALUE
                condition = condition.and(
                    TASK_STATE_INFO.DATE_TIME.lt(before)
                        .or(
                            TASK_STATE_INFO.DATE_TIME.eq(before)
                                .and(TASK_STATE_INFO.ID.lt(effectiveBeforeId))
                        )
                )
            }

            tx.select(
                TASK_STATE_INFO.ID,
                TASK.UID,
                TASK_TYPE.UID,
                TASK_STATE_INFO.DATE_TIME,
                TASK_STATE_INFO.STATE,
                TASK_STATE_INFO.PROGRESS,
                TASK_STATE_INFO.ERROR_MESSAGE,
            )
                .from(TASK_STATE_INFO)
                .join(TASK).on(TASK_STATE_INFO.TASK.eq(TASK.ID))
                .join(TASK_TYPE).on(TASK.TASK_TYPE.eq(TASK_TYPE.ID))
                .join(DEVICE).on(TASK_TYPE.DEVICE.eq(DEVICE.ID))
                .where(condition)
                .orderBy(TASK_STATE_INFO.DATE_TIME.desc(), TASK_STATE_INFO.ID.desc())
                .limit(limit)
                .fetch()
                .mapNotNull { rec ->
                    val stateInfoId = rec.get(TASK_STATE_INFO.ID) ?: return@mapNotNull null
                    val dateTime = rec.get(TASK_STATE_INFO.DATE_TIME) ?: return@mapNotNull null
                    TaskStateInfoHistoryEntryDto(
                        stateInfoId = stateInfoId,
                        taskUid = rec.get(TASK.UID) ?: 0L,
                        taskTypeUid = rec.get(TASK_TYPE.UID) ?: 0L,
                        dateTime = dateTime.toZonedDateTime(),
                        state = rec.get(TASK_STATE_INFO.STATE) ?: "",
                        progress = rec.get(TASK_STATE_INFO.PROGRESS) ?: 0.0,
                        errorMessage = rec.get(TASK_STATE_INFO.ERROR_MESSAGE) ?: "",
                    )
                }
        }
    }

    override fun getAllStateInfoHistoryCount(
        deviceUuid: String,
        before: java.time.OffsetDateTime?,
        beforeId: Long?,
        taskTypeUid: Long?,
    ): Int {
        return dsl.transactionResult { cfg ->
            val tx = using(cfg)

            var condition = DEVICE.UUID.eq(deviceUuid)
            if (taskTypeUid != null) {
                condition = condition.and(TASK_TYPE.UID.eq(taskTypeUid))
            }
            if (before != null) {
                val effectiveBeforeId = beforeId ?: Long.MAX_VALUE
                condition = condition.and(
                    TASK_STATE_INFO.DATE_TIME.lt(before)
                        .or(
                            TASK_STATE_INFO.DATE_TIME.eq(before)
                                .and(TASK_STATE_INFO.ID.lt(effectiveBeforeId))
                        )
                )
            }

            tx.selectCount()
                .from(TASK_STATE_INFO)
                .join(TASK).on(TASK_STATE_INFO.TASK.eq(TASK.ID))
                .join(TASK_TYPE).on(TASK.TASK_TYPE.eq(TASK_TYPE.ID))
                .join(DEVICE).on(TASK_TYPE.DEVICE.eq(DEVICE.ID))
                .where(condition)
                .fetchOne(0, Int::class.java) ?: 0
        }
    }
}
