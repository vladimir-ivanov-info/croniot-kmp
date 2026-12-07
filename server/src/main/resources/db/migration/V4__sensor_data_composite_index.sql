-- sensor_data: one composite index for the typical read (a device's sensor
-- over a date range, newest first) instead of three single-column ones.
--
--   WHERE device = ? AND sensortype = ? AND date_time BETWEEN ? AND ?
--   ORDER BY date_time DESC
--
-- The three single-column indexes (device, sensortype, date_time) can't
-- answer that with one scan, and every one of them is maintained on every
-- insert. The composite's leading column (device) also serves the
-- ON DELETE CASCADE lookup from `device`, and the retention purge
-- (WHERE date_time < cutoff) is a one-off range delete that does not need a
-- dedicated index. The partial unique index uq_sensor_data_device_boot_seq_idx
-- (device, boot_id, seq, sample_index) is untouched: ON CONFLICT DO NOTHING
-- on batch ingestion depends on it.
--
-- Plain CREATE INDEX (not CONCURRENTLY): it locks writes to sensor_data while
-- it builds, which is seconds for millions of rows and only delays MQTT
-- ingestion, but it keeps the migration transactional and compatible with the
-- jOOQ DDL parser. See the PR for when CONCURRENTLY is worth it.
CREATE INDEX IF NOT EXISTS idx_sensor_data_device_sensortype_datetime
    ON sensor_data (device, sensortype, date_time DESC);

-- jOOQ's DDL simulation (H2) ties idx_sensor_data_device to the FK and refuses
-- to drop it; real Postgres does not, so hide the drops from the code generator.
/* [jooq ignore start] */
DROP INDEX IF EXISTS idx_sensor_data_device;
DROP INDEX IF EXISTS idx_sensor_data_sensortype;
DROP INDEX IF EXISTS idx_sensor_data_datetime;
/* [jooq ignore stop] */
