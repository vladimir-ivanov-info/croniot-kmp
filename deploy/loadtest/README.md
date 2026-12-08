# Prueba de carga del servidor

Levanta en local el mismo stack que producción (`docker-compose.prod.yml` + el perfil elegido),
simula placas y apps y mide RAM, CPU, latencias y pérdidas. Solo necesita Docker: el generador
(`loadtest.py`) es Python sin dependencias y corre en un contenedor `python:3-alpine` en la misma red.

```bash
./gradlew :server:shadowJar
deploy/loadtest/run.sh small "1 10 50 200" 300    # 1 vCPU / 1 GB
deploy/loadtest/run.sh large "1 10 50 200" 300    # VPS actual: 6 vCPU, sin límites
```

Resultados en `deploy/loadtest/out/<perfil>/summary.md` (y los JSON/CSV crudos al lado). Al
acabar, también si falla, borra contenedores y volúmenes (proyecto compose `croniot-lt`).

## Qué hace

1. Arranca el stack con volúmenes vacíos y mide el **arranque en frío** (hasta que `/metrics`
   responde) y la RAM en reposo.
2. `loadtest.py setup`: crea las cuentas (10 placas por cuenta) y da de alta las placas como el
   firmware: `register_client`, 3 `register_sensor_type` y 1 `register_task_type`.
3. Siembra historial para que la BD sea más grande que la RAM de la máquina pequeña: 5 M filas de
   `sensor_data` (90 días de 10 placas), 600 000 de `device_log` y 90 días de tareas de la placa 0.
4. Reinicia solo el servidor y mide su arranque en frío con la BD llena (Flyway valida, MQTT).
5. Para cada nivel: `loadtest.py run --boards N` durante los segundos pedidos, muestreando
   `docker stats` y `/metrics` (heap, hilos). Al final cuenta en Postgres lo que llegó de verdad.
6. Consultas pesadas de historial con carga de fondo (`loadtest.py heavy`).

## Qué simula cada placa (por defecto, el "ritmo real")

| Flujo | Topic / ruta | Ritmo por placa |
|---|---|---|
| Arranque | `POST /api/iot/login` + 3 sensores + 1 tarea, MQTT con LWT, birth retenido | 1 vez, escalonado en `--ramp` s |
| Lecturas en vivo | `/<uuid>/sensor_data` (JSON, QoS 2) | `--live-rate` 0,19/s |
| Lecturas guardadas | `/iot_to_server/sensor_batch/<uuid>` (CBOR, QoS 1) | `--sensor-rate` 0,19 muestras/s en lotes cada `--batch-period` 60 s (~16 000/día) |
| Logs | `/iot_to_server/logs/<uuid>` (CBOR, QoS 1) | `--log-rate` 0,05 líneas/s, lotes cada 10 s |
| Eventos | `/iot_to_server/events/<uuid>` | `--event-rate` 1 cada 300 s |
| Tareas | la app hace `POST /api/add_task`; la placa responde `RECEIVED`, `RUNNING`, `COMPLETED` (QoS 2) | 1 cada `--task-period` 900 s |

Y hasta `--apps` (5) apps abiertas, una por cuenta: login JWT, suscritas a los sensores en vivo y al
progreso de las tareas de sus placas, latido `sensor_interest` (PR #60) y cada 30 s
`/taskConfiguration`, `/taskStateInfoHistory?limit=50` y `/api/feature_flags`.

**Ojo con el ritmo de las lecturas en vivo:** el firmware del riego de hoy publica cada sensor en
vivo cada 1-5 s (unas 4-5 lecturas/s por placa, `croniot-watering-system/Sensors/`), no 0,19/s.
El servidor no las guarda, pero las procesa una a una. Para medir ese caso:
`LT_EXTRA="--live-rate 4.6" deploy/loadtest/run.sh small "1 10 50" 300`.

## Qué se mide

- **MQTT→BD**: desde que la placa publica un lote hasta que recibe el ack del servidor en
  `/server/<uuid>/ack`, que solo se envía tras el commit en Postgres.
- **Vivo placa→app** y **progreso placa→app**: la lectura lleva su hora de envío en `value` (y el
  progreso en `errorMessage`), y la app calcula la diferencia al recibirlo del servidor.
- **Orden app→placa**: desde el `POST /api/add_task` hasta que la placa recibe la orden por MQTT.
- **API**: latencia de cada petición HTTP de las apps.
- **Pérdidas**: lo enviado frente a lo que hay en Postgres al final (filas con el `boot_id` de esa
  ejecución), y lecturas en vivo enviadas frente a recibidas por las apps.
- **RAM y CPU** por contenedor con `docker stats` (la RAM es la del cgroup sin la caché de disco
  inactiva) y heap/hilos de la JVM con `/metrics`.

## Cómo se emula la máquina pequeña

Los tres servicios van clavados a la misma CPU (`cpuset`, por defecto la 1), así que comparten un
solo núcleo como en una VM de 1 vCPU, y la JVM ve `availableProcessors() = 1`. La memoria la limitan
los `mem_limit` de `docker-compose.small.yml` (724 MB entre los tres, sin swap). El generador corre en
otras CPU (`LT_GEN_CPUSET`, por defecto 6-11). Diferencias con una VM real: el núcleo es de la máquina
de desarrollo (más rápido que una vCPU compartida de un VPS barato), no hay vecinos ruidosos y el
disco es local.
