package com.croniot.client.domain.models

/** What the server did with a new task (ADR 0016). */
enum class TaskDelivery {
    /** Sent to the device (or to it directly over BLE). */
    SENT,

    /** The device is offline: the server keeps it and sends it when the device reconnects, until it expires. */
    QUEUED,
}
