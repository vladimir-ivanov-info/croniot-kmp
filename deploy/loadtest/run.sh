#!/usr/bin/env bash
# Prueba de carga reproducible del stack de producción (servidor + Postgres + Mosquitto) en local.
#
#   ./gradlew :server:shadowJar                       # el JAR que mete en la imagen
#   deploy/loadtest/run.sh small "1 10 50 200" 300    # perfil, niveles de placas, segundos por nivel
#   deploy/loadtest/run.sh large "1 10 50 200" 300
#
# Resultados en deploy/loadtest/out/<perfil>/ (summary.md + JSON/CSV crudos). Al terminar borra los
# contenedores y volúmenes de la prueba (proyecto compose `croniot-lt`), también si falla.
#
# Variables: LT_STACK_CPUSET (CPU del stack; por defecto "1" en small y "0-5" en large),
# LT_GEN_CPUSET (CPU del generador, "6-11"), LT_NAME (subcarpeta de resultados, por defecto el perfil), SEED_SENSOR_ROWS (historial de sensor_data, 5 000 000),
# SEED_LOG_ROWS (600 000), SEED_TASKS (8 640 tareas = 90 días a una cada 15 min), HEAVY_AT (placas
# con carga de fondo durante las consultas pesadas, 50), LOGIN_MAX (por encima, las placas no hacen
# login IoT al arrancar, solo MQTT; 1000), LT_EXTRA (argumentos extra para `run`).
set -euo pipefail

PROFILE=${1:?uso: run.sh <small|large> "<niveles>" [segundos]}
LEVELS=${2:-"1 10 50 200"}
DUR=${3:-300}
cd "$(dirname "$0")/.."          # deploy/
# Las variables del shell ganan a --env-file en compose: quitar las CRONIOT_*/POSTGRES_* que tengas
# exportadas para que la prueba use solo los valores de prueba de loadtest.env (y nunca secretos reales).
# Se respetan CRONIOT_JAVA_OPTS y CRONIOT_DB_POOL_* para poder experimentar con ellas.
for v in $(compgen -e | grep -E '^(CRONIOT_|POSTGRES_|GHCR_REPO$|IMAGE_TAG$|COMPOSE_)' \
           | grep -v -E '^CRONIOT_(JAVA_OPTS|DB_POOL_)'); do unset "$v"; done
NAME=${LT_NAME:-$PROFILE}          # subcarpeta de resultados (p. ej. small-firmware)
OUT=loadtest/out/$NAME
mkdir -p "$OUT"
P=croniot-lt

FILES=(-f docker-compose.prod.yml)
case "$PROFILE" in
  small) FILES+=(-f docker-compose.small.yml); export LT_STACK_CPUSET=${LT_STACK_CPUSET:-1} ;;
  large) FILES+=(-f loadtest/docker-compose.loadtest-large.yml); export LT_STACK_CPUSET=${LT_STACK_CPUSET:-0-5} ;;
  *) echo "perfil desconocido: $PROFILE" >&2; exit 2 ;;
esac
FILES+=(-f loadtest/docker-compose.loadtest.yml)
export LT_UID=$(id -u) LT_GID=$(id -g)   # el generador escribe en out/ con tu usuario
DC=(docker compose -p "$P" --env-file loadtest/loadtest.env "${FILES[@]}")
PSQL=("${DC[@]}" exec -T db psql -U croniot -d croniot -v ON_ERROR_STOP=1 -tA)
MAX=$(echo "$LEVELS" | tr ' ' '\n' | sort -n | tail -1)
HEAVY_AT=${HEAVY_AT:-50}
[ "$HEAVY_AT" -gt "$MAX" ] && HEAVY_AT=$MAX

cleanup() {
  if [ -n "${OUT:-}" ] && [ -d "$OUT" ]; then  # últimos logs de cada servicio, para diagnosticar
    for s in server db mosquitto; do "${DC[@]}" logs --no-color --tail 300 "$s" > "$OUT/log-$s.txt" 2>&1 || true; done
    # y todos los avisos/errores del servidor (también los de antes de un reinicio), sin el INFO
    "${DC[@]}" logs --no-color server 2>&1 | grep -E 'WARN|ERROR|Exception|OutOfMemory|Terminating' \
      > "$OUT/log-server-errores.txt" || true
  fi
  "${DC[@]}" --profile loadgen down -v --remove-orphans >/dev/null 2>&1 || true
}
trap cleanup EXIT
cleanup

[ -f ../server/build/libs/server-1.0.0-all.jar ] || { echo "Falta el JAR: ./gradlew :server:shadowJar" >&2; exit 1; }
if [ ! -f loadtest/out/croniot-keystore.p12 ]; then   # certificado de usar y tirar
  docker run --rm --user "$(id -u):$(id -g)" -v "$PWD/loadtest/out:/o" amazoncorretto:21-alpine keytool -genkeypair -alias croniot \
    -keyalg EC -groupname secp256r1 -dname CN=loadtest -validity 30 -storetype PKCS12 \
    -keystore /o/croniot-keystore.p12 -storepass loadtest -keypass loadtest >/dev/null 2>&1
fi
"${DC[@]}" build -q server

# Muestras de `docker stats` (CPU %, memoria) cada ~2 s mientras dura un nivel.
sample() {
  local ids; ids=$("${DC[@]}" ps -q server db mosquitto)
  while :; do
    docker stats --no-stream --format '{{.Name}};{{.CPUPerc}};{{.MemUsage}}' $ids 2>/dev/null | sed "s/^/$(date +%s);/" >> "$1"
    sleep 1
  done
}
wait_http() {  # segundos hasta que /metrics responde dentro del contenedor
  local t0; t0=$(date +%s.%N)
  until "${DC[@]}" exec -T server wget -q -O /dev/null http://localhost:8090/metrics 2>/dev/null; do sleep 0.5; done
  echo "$(date +%s.%N) - $t0" | bc
}
loadgen() { "${DC[@]}" --profile loadgen run --rm -T loadgen "$@"; }

# 1) Arranque en frío del stack entero, con volúmenes vacíos (Flyway crea el esquema)
t0=$(date +%s.%N)
"${DC[@]}" up -d server db mosquitto >/dev/null 2>&1
wait_http >/dev/null
cold_all=$(echo "$(date +%s.%N) - $t0" | bc)
sleep 20
sample "$OUT/stats-idle.csv" & SP=$!; sleep 30; kill $SP; wait $SP 2>/dev/null || true
echo "{\"stack_frio_s\": $cold_all}" > "$OUT/cold.json"
echo "[$PROFILE] stack en frío: ${cold_all}s"

# 2) Alta de las placas como el firmware, e historial sembrado para que la BD sea más grande que la RAM
loadgen setup --boards "$MAX" --state "/out/$NAME/state.json" | tee "$OUT/setup.json"
SEED_SENSOR_ROWS=${SEED_SENSOR_ROWS:-5000000}; SEED_LOG_ROWS=${SEED_LOG_ROWS:-600000}; SEED_TASKS=${SEED_TASKS:-8640}
t0=$(date +%s)
"${PSQL[@]}" >/dev/null <<SQL
UPDATE account SET is_admin = true WHERE email = 'lt-t-0@loadtest.local';
-- 90 días de lecturas de las 10 primeras placas (filas antiguas, sin boot_id)
INSERT INTO sensor_data (device, sensortype, value, date_time)
SELECT st.device, st.id, round((random() * 100)::numeric, 2)::text,
       now() - make_interval(secs => g * 90 * 86400.0 / ($SEED_SENSOR_ROWS / 30))
FROM (SELECT st.id, st.device FROM sensor_type st JOIN device d ON d.id = st.device
      WHERE d.uuid BETWEEN 'lt-t-board-00000' AND 'lt-t-board-00009') st
CROSS JOIN generate_series(1, $SEED_SENSOR_ROWS / 30) g;
INSERT INTO device_log (device, boot_id, seq, uptime_ms, level, tag, message, received_at)
SELECT d.id, 1, g, g * 1000, 2, 'seed', 'lectura ADC canal=1 valor=' || (g % 4096),
       now() - make_interval(secs => g * 14 * 86400.0 / ($SEED_LOG_ROWS / 10))
FROM (SELECT id FROM device WHERE uuid BETWEEN 'lt-t-board-00000' AND 'lt-t-board-00009') d CROSS JOIN generate_series(1, $SEED_LOG_ROWS / 10) g;
-- La placa 0 con 90 días de tareas (una cada 15 min, 3 estados cada una): la consulta pesada de la app
INSERT INTO task (uid, task_type)
SELECT 100000000 + g, tt.id FROM task_type tt JOIN device d ON d.id = tt.device, generate_series(1, $SEED_TASKS) g
WHERE d.uuid = 'lt-t-board-00000';
INSERT INTO task_state_info (date_time, state, progress, error_message, task)
SELECT now() - make_interval(mins => (t.uid - 100000000)::int * 15) + s.o * interval '1 second', s.state, s.p, '', t.id
FROM task t JOIN task_type tt ON tt.id = t.task_type JOIN device d ON d.id = tt.device
CROSS JOIN (VALUES (0, 'RECEIVED', 0.0), (1, 'RUNNING', 50.0), (2, 'COMPLETED', 100.0)) s(o, state, p)
WHERE d.uuid = 'lt-t-board-00000' AND t.uid > 100000000;
VACUUM ANALYZE;
SQL
echo "{\"seed_s\": $(( $(date +%s) - t0 )), \"db_bytes\": $("${PSQL[@]}" -c "select pg_database_size('croniot')")}" > "$OUT/seed.json"
cat "$OUT/seed.json"

# 3) Arranque en frío del servidor solo (JVM + Flyway + MQTT) con la BD ya llena
t0=$(date +%s.%N)
"${DC[@]}" restart server >/dev/null 2>&1
wait_http >/dev/null
cold_server=$(echo "$(date +%s.%N) - $t0" | bc)
echo "{\"stack_frio_s\": $cold_all, \"servidor_frio_s\": $cold_server}" > "$OUT/cold.json"
echo "[$PROFILE] servidor en frío con datos: ${cold_server}s"
sleep 15

# 4) Niveles de carga
for N in $LEVELS; do
  RID=$(date +%s)
  sample "$OUT/stats-$N.csv" & SP=$!
  # Por encima de LOGIN_MAX placas no se repite la tormenta de logins (ya medida en los niveles
  # bajos): las placas solo se conectan por MQTT, como tras reiniciar el servidor.
  NOLOGIN=""; [ "$N" -gt "${LOGIN_MAX:-1000}" ] && NOLOGIN="--no-login"
  loadgen run --boards "$N" --duration "$DUR" --run-id "$RID" --state "/out/$NAME/state.json" \
    --out "/out/$NAME/run-$N.json" $NOLOGIN ${LT_EXTRA:-} | tail -1
  kill $SP; wait $SP 2>/dev/null || true
  BASE=$(python3 -c "import json;print(json.load(open('$OUT/run-$N.json'))['boot_base'])")
  "${PSQL[@]}" -c "select json_build_object(
      'sensor_rows', (select count(*) from sensor_data where boot_id >= $BASE and boot_id < $BASE + 10000),
      'log_rows',    (select count(*) from device_log  where boot_id >= $BASE and boot_id < $BASE + 10000),
      'event_rows',  (select count(*) from device_event where boot_id >= $BASE and boot_id < $BASE + 10000),
      'task_states', (select count(*) from task_state_info where error_message like 'lt:$RID:%'),
      'db_bytes',    pg_database_size('croniot'))" > "$OUT/db-$N.json"
  "${DC[@]}" ps --format '{{.Name}} {{.Status}}' > "$OUT/ps-$N.txt"
  sleep 10
done

# 5) Consultas pesadas de historial con carga de fondo
sample "$OUT/stats-heavy.csv" & SP=$!
loadgen run --boards "$HEAVY_AT" --duration 120 --run-id "$(date +%s)" --state "/out/$NAME/state.json" \
  --out "/out/$NAME/run-heavy-bg.json" >/dev/null &
BG=$!
sleep 30
loadgen heavy --out "/out/$NAME/heavy.json" | tail -1
wait $BG || true
kill $SP; wait $SP 2>/dev/null || true
"${DC[@]}" ps --format '{{.Name}} {{.Status}}' > "$OUT/ps-final.txt"
docker inspect -f '{{.Name}} OOMKilled={{.State.OOMKilled}} Restarts={{.RestartCount}}' $("${DC[@]}" ps -aq) > "$OUT/oom.txt"

python3 loadtest/summarize.py "$OUT" | tee "$OUT/summary.md"
