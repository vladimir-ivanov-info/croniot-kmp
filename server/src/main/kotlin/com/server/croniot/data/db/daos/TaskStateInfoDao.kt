package com.server.croniot.data.db.daos

import croniot.models.TaskStateInfo

interface TaskStateInfoDao {

    // fun insert(task: Task, taskStateInfo: TaskStateInfo): Long
    fun insert(taskStateInfo: TaskStateInfo, taskId: Long): Long

    /** The most recent state stored for the task (by time, then insertion order), or null. */
    fun latestState(taskId: Long): String?
}
