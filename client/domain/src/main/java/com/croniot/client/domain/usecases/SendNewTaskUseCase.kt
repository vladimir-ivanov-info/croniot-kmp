package com.croniot.client.domain.usecases

import Outcome
import com.croniot.client.domain.errors.TaskError
import com.croniot.client.domain.models.TaskDelivery

interface SendNewTaskUseCase {
    suspend operator fun invoke(
        deviceUuid: String,
        taskTypeUid: Long,
        parametersValues: Map<Long, String>
    ): Outcome<TaskDelivery, TaskError>
}
