package com.server.croniot.data.db.daos

import com.server.croniot.jooq.tables.Device.Companion.DEVICE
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
import java.time.ZoneId
import javax.inject.Inject
import kotlin.random.Random

class TaskDaoJooqImpl @Inject constructor(
    private val dsl: DSLContext,
) : TaskDao {

    override fun create(taskTypeId: Long, taskTypeUid: Long): Task? {
        val taskUid = Random.nextLong(from = 0, until = Long.MAX_VALUE)

        val insertedId: Long? = dsl.transactionResult { config ->
            val tx = using(config)

            tx.insertInto(TASK)
                .set(TASK.UID, taskUid)
                .set(TASK.TASK_TYPE, taskTypeId)
                .returning(TASK.ID)
                .fetchOne()
                ?.get(TASK.ID)
        }

        if (insertedId == null) {
            return null
        }

        return Task(
            uid = taskUid,
            taskTypeUid = taskTypeUid,
            parametersValues = mutableMapOf(),
        )
    }

    override fun insert(task: Task): Long {
        // TODO implement jOOQ insert
        return -1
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

            val taskUidByTaskId: Map<Long, Long> =
                taskRows
                    .mapNotNull { r ->
                        val id = r.get(TASK.ID)
                        val uid = r.get(TASK.UID)
                        if (id != null && uid != null) id to uid else null
                    }
                    .toMap()

            // Only the newest state of each task (DISTINCT ON), not every state of every task: the
            // app calls this each time it opens a device, and a device collects three or more
            // states per task forever. Loading all of them to keep one per task cost memory and
            // time in proportion to the device's whole history. Joined by device instead of
            // `task IN (<every task id>)`, which also grew without limit (one bind value per task).
            val latestRecs = tx
                .selectDistinct(
                    TASK_STATE_INFO.TASK,
                    TASK_STATE_INFO.DATE_TIME,
                    TASK_STATE_INFO.STATE,
                    TASK_STATE_INFO.PROGRESS,
                    TASK_STATE_INFO.ERROR_MESSAGE,
                )
                .on(TASK_STATE_INFO.TASK)
                .from(TASK_STATE_INFO)
                .join(TASK).on(TASK_STATE_INFO.TASK.eq(TASK.ID))
                .join(TASK_TYPE).on(TASK.TASK_TYPE.eq(TASK_TYPE.ID))
                .join(DEVICE).on(TASK_TYPE.DEVICE.eq(DEVICE.ID))
                .where(DEVICE.UUID.eq(deviceUuid))
                .and(TASK_STATE_INFO.DATE_TIME.isNotNull)
                .orderBy(TASK_STATE_INFO.TASK, TASK_STATE_INFO.DATE_TIME.desc(), TASK_STATE_INFO.ID.desc())
                .fetch()

            val latestStateByTaskId: Map<Long, TaskStateInfo> =
                latestRecs.associate { rec ->
                    val taskId = rec.get(TASK_STATE_INFO.TASK)!!
                    taskId to TaskStateInfo(
                        taskUid = taskUidByTaskId[taskId] ?: 0L,
                        dateTime = rec.get(TASK_STATE_INFO.DATE_TIME)!!.toZonedDateTime(),
                        state = rec.get(TASK_STATE_INFO.STATE) ?: "",
                        progress = rec.get(TASK_STATE_INFO.PROGRESS) ?: 0.0,
                        errorMessage = rec.get(TASK_STATE_INFO.ERROR_MESSAGE) ?: "",
                    )
                }

            taskRows.map { r ->
                val taskId = r.get(TASK.ID)!!
                val taskUid = r.get(TASK.UID)!!
                val taskTypeUid = r.get(TASK_TYPE.UID)!!
                val mostRecentStateInfo = latestStateByTaskId[taskId]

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
