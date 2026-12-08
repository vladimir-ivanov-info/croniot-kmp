package com.server.croniot.services

import com.server.croniot.controllers.TaskController
import com.server.croniot.mqtt.DeviceLogRecord
import croniot.models.TaskProgressUpdate
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class TaskEventTrackerTest {

    private val taskController: TaskController = mockk(relaxUnitFun = true)
    private val tracker = TaskEventTracker(taskController)

    private fun event(seq: Long, message: String, tag: String = "task_final") =
        DeviceLogRecord(seq = seq, uptimeMs = 0, level = 2, tag = tag, message = message)

    @Test
    fun `a task_final event reaches the task controller as a journal update`() {
        tracker.onEvents(
            "dev-1",
            listOf(event(1, "taskTypeUid=1 taskUid=42 state=ERROR error=Missing parameter: duration (2)")),
        )

        verify(exactly = 1) {
            taskController.addTaskProgress(
                "dev-1",
                TaskProgressUpdate(1L, 42L, "ERROR", 0.0, "Missing parameter: duration (2)"),
                fromJournal = true,
            )
        }
    }

    @Test
    fun `other events and unreadable ones are ignored`() {
        tracker.onEvents(
            "dev-1",
            listOf(
                event(1, "taskTypeUid=1 taskUid=42 state=COMPLETED error=", tag = "ota_confirmed"),
                event(2, "taskTypeUid=1 state=COMPLETED error="),
                event(3, "taskTypeUid=1 taskUid=42 state=RUNNING error="),
            ),
        )

        verify(exactly = 0) { taskController.addTaskProgress(any(), any(), any()) }
    }

    @Test
    fun `parse reads a completed task with an empty error`() {
        val update = TaskEventTracker.parse("taskTypeUid=1 taskUid=42 state=COMPLETED error=")

        assertEquals(TaskProgressUpdate(1L, 42L, "COMPLETED", 100.0, ""), update)
    }

    @Test
    fun `parse reads an aborted task whose message has spaces and punctuation`() {
        val update = TaskEventTracker.parse(
            "taskTypeUid=7 taskUid=10000005 state=ABORTED error=The device restarted while the task was running (watchdog)",
        )

        assertEquals("ABORTED", update?.state)
        assertEquals(10000005L, update?.taskUid)
        assertEquals("The device restarted while the task was running (watchdog)", update?.errorMessage)
    }

    @Test
    fun `parse rejects a state that does not end a task`() {
        assertNull(TaskEventTracker.parse("taskTypeUid=1 taskUid=42 state=RUNNING error="))
    }
}
