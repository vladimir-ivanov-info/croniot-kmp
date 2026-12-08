-- Task identity and the delivery queue (ADR 0016, documentation/server.md).
--
-- V5, not V4: croniot-kmp #61 (sensor_data) adds V4. If this is merged
-- first, renumber it to V4 (Flyway refuses an older version applied after
-- a newer one).

-- 1. task.uid comes from a sequence and is unique (it was
-- Random.nextLong(1, 10000001), with no constraint). The device reads it as
-- a 32-bit int (croniot-iot TaskData), hence MAXVALUE. It starts above the
-- old random range, so a new uid never repeats an old one.
CREATE SEQUENCE IF NOT EXISTS task_uid_seq START WITH 10000001 MAXVALUE 2147483647;

/* [jooq ignore start] */
-- Past any uid already in range. The ghost tasks of the old
-- TaskController.handleNewTask used uids up to Long.MAX_VALUE: those are
-- out of the device's range and are left alone.
SELECT setval('task_uid_seq', GREATEST(10000000, (SELECT COALESCE(MAX(uid), 0) FROM task WHERE uid < 2147483647)));

-- Old random uids could collide, and rows without uid could exist: keep the
-- oldest row of each uid and give the others a new one, or the UNIQUE
-- below would fail.
UPDATE task SET uid = nextval('task_uid_seq')
WHERE uid IS NULL
   OR id NOT IN (SELECT MIN(id) FROM task WHERE uid IS NOT NULL GROUP BY uid);
/* [jooq ignore stop] */

ALTER TABLE task ALTER COLUMN uid SET NOT NULL;
ALTER TABLE task ADD CONSTRAINT uq_task_uid UNIQUE (uid);

-- 2. Delivery queue. A task is pending from its creation until the device
-- reports any state for it; meanwhile the server sends it again when the
-- device comes back online and every retry interval while it is online,
-- until expires_at (then it ends as EXPIRED). Existing tasks are not
-- pending: they are history, never resent.
ALTER TABLE task ADD COLUMN created_at TIMESTAMPTZ(6) NOT NULL DEFAULT NOW();
ALTER TABLE task ADD COLUMN pending_delivery BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE task ADD COLUMN expires_at TIMESTAMPTZ(6);
ALTER TABLE task ADD COLUMN last_sent_at TIMESTAMPTZ(6);

CREATE INDEX IF NOT EXISTS idx_task_pending_delivery ON task (expires_at) WHERE pending_delivery;
