package croniot.models

import assertk.assertThat
import assertk.assertions.isEqualTo
import org.junit.jupiter.api.Test

class TaskStateTest {

    @Test
    fun `WHEN name is a known enum value THEN fromString resolves it`() {
        assertThat(TaskState.fromString("RUNNING")).isEqualTo(TaskState.RUNNING)
    }

    @Test
    fun `WHEN value is unknown THEN fromString falls back to UNDEFINED`() {
        assertThat(TaskState.fromString("NOT_A_REAL_STATE")).isEqualTo(TaskState.UNDEFINED)
    }

    @Test
    fun `WHEN input is lowercase THEN fromString falls back to UNDEFINED (case sensitive)`() {
        assertThat(TaskState.fromString("running")).isEqualTo(TaskState.UNDEFINED)
    }

    @Test
    fun `completed, error and aborted end a task`() {
        assertThat(TaskState.isTerminal("COMPLETED")).isEqualTo(true)
        assertThat(TaskState.isTerminal("ERROR")).isEqualTo(true)
        assertThat(TaskState.isTerminal("ABORTED")).isEqualTo(true)
        assertThat(TaskState.isTerminal("EXPIRED")).isEqualTo(true)
    }

    @Test
    fun `progress states and switch values do not end a task`() {
        assertThat(TaskState.isTerminal("RUNNING")).isEqualTo(false)
        assertThat(TaskState.isTerminal("RECEIVED")).isEqualTo(false)
        assertThat(TaskState.isTerminal("QUEUED")).isEqualTo(false)
        assertThat(TaskState.isTerminal("on")).isEqualTo(false)
    }
}
