package com.croniot.client.domain.usecases

import Outcome
import com.croniot.client.domain.errors.TaskError
import com.croniot.client.domain.models.Task
import com.croniot.client.domain.models.TaskDelivery
import com.croniot.client.domain.repositories.TasksRepository

class SendNewTaskUseCaseImpl(
    private val tasksRepository: TasksRepository
) : SendNewTaskUseCase {

    override suspend operator fun invoke(deviceUuid: String, taskTypeUid: Long, parametersValues: Map<Long, String>): Outcome<TaskDelivery, TaskError> {
        val newTask = Task(
            deviceUuid = deviceUuid,
            taskTypeUid = taskTypeUid,
            parametersValues = parametersValues.toMutableMap()
        )
        return tasksRepository.sendNewTask(newTask)
    }
}
