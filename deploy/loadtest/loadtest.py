#!/usr/bin/env python3
"""Prueba de carga de Croniot: N placas simuladas + M apps contra un servidor real.

Solo biblioteca estándar (asyncio): sin pip install. Lo lanza `run.sh` dentro de un contenedor
`python:3-alpine` en la misma red que el stack, pero también funciona desde el host.

Subcomandos:
  setup   registra las cuentas y las placas como el firmware (register_client + sensores + tareas)
          y guarda sus credenciales en --state.
  run     arranca las placas (login IoT, MQTT con LWT, birth) y las apps, y genera tráfico durante
          --duration segundos. Escribe un resumen JSON en --out.
  heavy   consultas pesadas de historial (taskConfiguration, historial de tareas, logs de admin).

Qué publica cada placa (los mismos topics, QoS y formatos que croniot-iot):
  /<uuid>/sensor_data                   JSON MessageSensorData, QoS 2   (lectura en vivo)
  /iot_to_server/sensor_batch/<uuid>    CBOR [bootId,2,firstSeq,count,[[uid,t0,dt,[f64..]]..]], QoS 1
  /iot_to_server/logs/<uuid>            CBOR [bootId,0,firstSeq,count,[[seq,up,lvl,tag,msg]..]], QoS 1
  /iot_to_server/events/<uuid>          igual, stream 1, QoS 1
  /iot_to_server/status/<uuid>          birth {"boot":N} retenido QoS 1; LWT "offline"
  /iot_to_server/task_progress_update/<uuid>  JSON TaskProgressUpdate, QoS 2
y escucha /server/<uuid>/# (acks y órdenes de tareas).
"""
import argparse
import asyncio
import concurrent.futures
import http.client
import json
import math
import os
import random
import struct
import sys
import time
import urllib.parse

# ----------------------------------------------------------------------------------------------
# CBOR mínimo (el mismo subconjunto que escribe croniot-iot y lee CborReader del servidor)
# ----------------------------------------------------------------------------------------------


def _cbor_head(major, n):
    if n < 24:
        return bytes([(major << 5) | n])
    if n < 0x100:
        return bytes([(major << 5) | 24, n])
    if n < 0x10000:
        return bytes([(major << 5) | 25]) + struct.pack(">H", n)
    if n < 0x100000000:
        return bytes([(major << 5) | 26]) + struct.pack(">I", n)
    return bytes([(major << 5) | 27]) + struct.pack(">Q", n)


def cbor(obj):
    if isinstance(obj, bool):
        raise TypeError("bool no soportado")
    if isinstance(obj, int):
        return _cbor_head(0, obj)
    if isinstance(obj, float):
        return b"\xfb" + struct.pack(">d", obj)
    if isinstance(obj, str):
        b = obj.encode()
        return _cbor_head(3, len(b)) + b
    if isinstance(obj, list):
        return _cbor_head(4, len(obj)) + b"".join(cbor(x) for x in obj)
    raise TypeError(type(obj))


# ----------------------------------------------------------------------------------------------
# Cliente MQTT 3.1.1 mínimo
# ----------------------------------------------------------------------------------------------


def _mqtt_str(s):
    b = s.encode() if isinstance(s, str) else s
    return struct.pack(">H", len(b)) + b


def _mqtt_len(n):
    out = bytearray()
    while True:
        d = n % 128
        n //= 128
        if n:
            d |= 0x80
        out.append(d)
        if not n:
            return bytes(out)


class Mqtt:
    def __init__(self, host, port, client_id, keepalive=60, will=None, on_message=None, stats=None):
        self.host, self.port, self.client_id = host, port, client_id
        self.keepalive, self.will, self.on_message = keepalive, will, on_message
        self.stats = stats
        self._pid = 0
        self._inflight = {}  # pid -> qos de lo que publicamos y aún no está confirmado
        self._connack = None
        self._suback = {}
        self.closed = False
        self.reader = self.writer = None

    def _next_pid(self):
        self._pid = self._pid % 65535 + 1
        return self._pid

    async def connect(self):
        self.reader, self.writer = await asyncio.open_connection(self.host, self.port)
        flags = 0x02  # clean session, como el firmware y el servidor
        payload = _mqtt_str(self.client_id)
        if self.will:
            topic, msg, qos, retain = self.will
            flags |= 0x04 | (qos << 3) | (0x20 if retain else 0)
            payload += _mqtt_str(topic) + _mqtt_str(msg)
        var = _mqtt_str("MQTT") + bytes([4, flags]) + struct.pack(">H", self.keepalive)
        body = var + payload
        self._connack = asyncio.get_running_loop().create_future()
        self.writer.write(b"\x10" + _mqtt_len(len(body)) + body)
        self._reader_task = asyncio.create_task(self._read_loop())
        await asyncio.wait_for(self._connack, 30)
        self._ping_task = asyncio.create_task(self._ping_loop())

    async def _ping_loop(self):
        try:
            while not self.closed:
                await asyncio.sleep(self.keepalive / 2)
                self.writer.write(b"\xc0\x00")
        except Exception:
            pass

    async def _read_loop(self):
        r = self.reader
        try:
            while True:
                h = await r.readexactly(1)
                mult, n = 1, 0
                while True:
                    d = (await r.readexactly(1))[0]
                    n += (d & 0x7F) * mult
                    if not d & 0x80:
                        break
                    mult *= 128
                body = await r.readexactly(n) if n else b""
                self._handle(h[0], body)
        except (asyncio.IncompleteReadError, ConnectionError, OSError):
            pass
        finally:
            if not self.closed and self.stats is not None:
                self.stats["mqtt_disconnects"] = self.stats.get("mqtt_disconnects", 0) + 1
            self.closed = True

    def _handle(self, h, body):
        t = h >> 4
        if t == 2:  # CONNACK
            if not self._connack.done():
                if body[1] == 0:
                    self._connack.set_result(True)
                else:
                    self._connack.set_exception(RuntimeError(f"CONNACK rc={body[1]}"))
        elif t == 3:  # PUBLISH
            qos = (h >> 1) & 3
            tl = struct.unpack(">H", body[:2])[0]
            topic = body[2:2 + tl].decode()
            i = 2 + tl
            if qos:
                pid = body[i:i + 2]
                i += 2
                self.writer.write((b"\x40\x02" if qos == 1 else b"\x50\x02") + pid)
            if self.on_message:
                try:
                    self.on_message(topic, body[i:])
                except Exception as e:  # nunca tumbar el lector por un mensaje raro
                    if self.stats is not None:
                        self.stats.setdefault("handler_errors", []).append(repr(e)[:200])
        elif t == 4 or t == 7:  # PUBACK / PUBCOMP
            self._inflight.pop(struct.unpack(">H", body[:2])[0], None)
        elif t == 5:  # PUBREC -> PUBREL
            self.writer.write(b"\x62\x02" + body[:2])
        elif t == 6:  # PUBREL (QoS 2 entrante) -> PUBCOMP
            self.writer.write(b"\x70\x02" + body[:2])
        elif t == 9:  # SUBACK
            f = self._suback.pop(struct.unpack(">H", body[:2])[0], None)
            if f and not f.done():
                f.set_result(body[2:])

    def publish(self, topic, payload, qos=0, retain=False):
        if self.closed:
            if self.stats is not None:
                self.stats["publish_on_closed"] = self.stats.get("publish_on_closed", 0) + 1
            return
        if isinstance(payload, str):
            payload = payload.encode()
        var = _mqtt_str(topic)
        if qos:
            pid = self._next_pid()
            self._inflight[pid] = qos
            var += struct.pack(">H", pid)
        body = var + payload
        self.writer.write(bytes([0x30 | (qos << 1) | (1 if retain else 0)]) + _mqtt_len(len(body)) + body)

    async def subscribe(self, filters):
        pid = self._next_pid()
        body = struct.pack(">H", pid) + b"".join(_mqtt_str(t) + bytes([q]) for t, q in filters)
        f = asyncio.get_running_loop().create_future()
        self._suback[pid] = f
        self.writer.write(b"\x82" + _mqtt_len(len(body)) + body)
        await asyncio.wait_for(f, 30)

    @property
    def inflight(self):
        return len(self._inflight)

    async def close(self, graceful=True):
        if self.writer is None:
            return
        try:
            if graceful and not self.closed:
                self.writer.write(b"\xe0\x00")
                await self.writer.drain()
        except Exception:
            pass
        self.closed = True
        for t in (getattr(self, "_ping_task", None), getattr(self, "_reader_task", None)):
            if t:
                t.cancel()
        try:
            self.writer.close()
        except Exception:
            pass


# ----------------------------------------------------------------------------------------------
# HTTP (bloqueante, en un pool de hilos: el volumen HTTP es pequeño comparado con MQTT)
# ----------------------------------------------------------------------------------------------


class Http:
    def __init__(self, base, threads=32):
        u = urllib.parse.urlparse(base)
        self.host, self.port = u.hostname, u.port or 80
        self.pool = concurrent.futures.ThreadPoolExecutor(threads)

    def _do(self, method, path, body, token, timeout):
        conn = http.client.HTTPConnection(self.host, self.port, timeout=timeout)
        headers = {"Content-Type": "application/json", "Accept": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        data = json.dumps(body) if body is not None else None
        t0 = time.perf_counter()
        try:
            conn.request(method, path, body=data, headers=headers)
            resp = conn.getresponse()
            raw = resp.read()
            return resp.status, raw, time.perf_counter() - t0
        finally:
            conn.close()

    async def call(self, method, path, body=None, token=None, timeout=60):
        loop = asyncio.get_running_loop()
        return await loop.run_in_executor(self.pool, self._do, method, path, body, token, timeout)


# ----------------------------------------------------------------------------------------------
# Métricas
# ----------------------------------------------------------------------------------------------


class Lat:
    """Latencias en ms por categoría."""

    def __init__(self):
        self.d = {}

    def add(self, k, ms):
        self.d.setdefault(k, []).append(ms)

    @staticmethod
    def pct(v, p):
        if not v:
            return None
        v = sorted(v)
        return round(v[min(len(v) - 1, int(math.ceil(p / 100 * len(v))) - 1)], 1)

    def summary(self):
        return {k: {"n": len(v), "p50": self.pct(v, 50), "p95": self.pct(v, 95), "p99": self.pct(v, 99),
                    "max": round(max(v), 1)} for k, v in sorted(self.d.items())}


def now_ms():
    return int(time.time() * 1000)


SENSORS = [  # (uid, nombre) como el sistema de riego
    (1, "Batería"), (2, "Panel solar"), (3, "Señal WiFi"),
]
TASK_TYPE_UID = 1
TASK_PARAM_UID = 1


def sensor_type(uid, name):
    return {"uid": uid, "name": name, "description": f"{name} (loadtest)",
            "parameters": [{"uid": 1, "name": "valor", "type": "number", "unit": "u",
                            "description": "valor", "constraints": {"minValue": "0", "maxValue": "100"}}]}


def task_type():
    return {"uid": TASK_TYPE_UID, "name": "Regar", "description": "Riego (loadtest)",
            "parameters": [{"uid": TASK_PARAM_UID, "name": "duración", "type": "number", "unit": "s",
                            "description": "duración", "constraints": {"minValue": "0", "maxValue": "999999999999999"}}]}


# ----------------------------------------------------------------------------------------------
# setup
# ----------------------------------------------------------------------------------------------


async def cmd_setup(a):
    http_ = Http(a.http, a.http_threads)
    state = {"accounts": [], "boards": []}
    n_acc = max(1, math.ceil(a.boards / a.boards_per_account))
    tag = a.tag
    for i in range(n_acc):
        acc = {"email": f"lt-{tag}-{i}@loadtest.local", "password": "loadtest-pass-123", "uuid": f"lt-{tag}-acc-{i}"}
        st, raw, _ = await http_.call("POST", "/api/register_account", {
            "accountUuid": acc["uuid"], "nickname": f"lt{i}", "email": acc["email"], "password": acc["password"]})
        if st != 200:
            sys.exit(f"register_account {acc['email']} -> {st} {raw[:200]!r}")
        state["accounts"].append(acc)

    sem = asyncio.Semaphore(a.http_threads)
    errors = []

    async def reg(i):
        acc = state["accounts"][i // a.boards_per_account]
        b = {"uuid": f"lt-{tag}-board-{i:05d}", "account": acc["email"], "password": acc["password"], "idx": i}
        async with sem:
            st, raw, _ = await http_.call("POST", "/api/register_client", {
                "accountEmail": acc["email"], "accountPassword": acc["password"], "deviceUuid": b["uuid"],
                "deviceName": f"Placa {i}", "deviceDescription": "loadtest"})
            res = json.loads(raw) if st == 200 else {}
            if not res.get("success"):
                errors.append(f"register_client {b['uuid']} -> {st} {raw[:120]!r}")
                return
            b["token"] = res["message"]
            for uid, name in SENSORS:
                await http_.call("POST", "/api/register_sensor_type", {
                    "deviceUuid": b["uuid"], "deviceToken": b["token"], "sensorType": sensor_type(uid, name)})
            await http_.call("POST", "/api/register_task_type", {
                "deviceUuid": b["uuid"], "deviceToken": b["token"], "taskType": task_type()})
        state["boards"].append(b)

    t0 = time.time()
    await asyncio.gather(*(reg(i) for i in range(a.boards)))
    state["boards"].sort(key=lambda b: b["idx"])
    with open(a.state, "w") as f:
        json.dump(state, f)
    print(json.dumps({"setup_boards": len(state["boards"]), "accounts": n_acc, "errors": errors[:5],
                      "n_errors": len(errors), "seconds": round(time.time() - t0, 1)}))
    http_.pool.shutdown()


# ----------------------------------------------------------------------------------------------
# run
# ----------------------------------------------------------------------------------------------


class Ctx:
    def __init__(self, a):
        self.a = a
        self.lat = Lat()
        self.stats = {}
        self.stop = False
        self.run_id = a.run_id
        self.raw = []  # (s desde el inicio, stream, ms) de cada ack: para ver si las colas se agrupan
        self.t0 = time.perf_counter()

    def inc(self, k, n=1):
        self.stats[k] = self.stats.get(k, 0) + n


async def poisson(rate):
    """Espera un intervalo exponencial para un proceso de Poisson de `rate` eventos/s."""
    await asyncio.sleep(random.expovariate(rate))


class Board:
    def __init__(self, ctx, info, boot_id):
        self.ctx, self.info = ctx, info
        self.uuid = info["uuid"]
        self.boot = boot_id
        self.seq = {0: 1, 1: 1, 2: 1}
        self.pending = {0: [], 1: [], 2: []}  # stream -> [(lastSeq, t_envío, nº registros/muestras)]
        self.samples = {uid: [] for uid, _ in SENSORS}
        self.logs = []
        self.mqtt = None
        self.watched = False

    # --- MQTT entrante ---
    def on_message(self, topic, payload):
        c = self.ctx
        if topic.endswith("/ack"):
            m = json.loads(payload)
            stream = {"logs": 0, "events": 1, "data": 2}[m["stream"]]
            now = time.perf_counter()
            keep = []
            for last, t, n in self.pending[stream]:
                if last <= m["upToSeq"]:
                    c.lat.add(("mqtt_bd_" + m["stream"]), (now - t) * 1000)
                    c.raw.append((round(t - c.t0, 2), m["stream"][0], round((now - t) * 1000)))
                    c.inc(f"acked_{m['stream']}", n)
                else:
                    keep.append((last, t, n))
            self.pending[stream] = keep
        elif "/task_type/" in topic:
            m = json.loads(payload)
            sent = m.get("parametersValues", {}).get(str(TASK_PARAM_UID))
            c.inc("task_cmds_received")
            if sent and sent.isdigit():
                c.lat.add("tarea_app_a_placa", now_ms() - int(sent))
            asyncio.create_task(self.run_task(m["taskTypeUid"], m["taskUid"]))

    async def run_task(self, task_type_uid, task_uid):
        # RECEIVED al momento, RUNNING y COMPLETED después, como TaskBase en croniot-iot.
        for state, delay, prog in (("RECEIVED", 0.05, 0.0), ("RUNNING", 0.5, 50.0), ("COMPLETED", 1.0, 100.0)):
            await asyncio.sleep(delay)
            if self.ctx.stop:
                return
            self.mqtt.publish(f"/iot_to_server/task_progress_update/{self.uuid}", json.dumps({
                "taskTypeUid": task_type_uid, "taskUid": task_uid, "state": state, "progress": prog,
                "errorMessage": f"lt:{self.ctx.run_id}:{now_ms()}"}), qos=2)
            self.ctx.inc("task_progress_sent")

    # --- arranque como el firmware ---
    async def login(self, http_):
        st, raw, dt = await http_.call("POST", "/api/iot/login", {
            "email": self.info["account"], "password": self.info["password"], "deviceUuid": self.uuid,
            "deviceToken": self.info["token"], "deviceProperties": {}})
        self.ctx.lat.add("http_iot_login", dt * 1000)
        if st != 200:
            self.ctx.inc(f"http_err_iot_login_{st}")
        # el firmware vuelve a declarar sensores y tareas en cada arranque
        for uid, name in SENSORS:
            st, raw, dt = await http_.call("POST", "/api/register_sensor_type", {
                "deviceUuid": self.uuid, "deviceToken": self.info["token"], "sensorType": sensor_type(uid, name)})
            self.ctx.lat.add("http_register_sensor_type", dt * 1000)
        st, raw, dt = await http_.call("POST", "/api/register_task_type", {
            "deviceUuid": self.uuid, "deviceToken": self.info["token"], "taskType": task_type()})
        self.ctx.lat.add("http_register_task_type", dt * 1000)

    async def connect(self):
        a = self.ctx.a
        self.mqtt = Mqtt(a.mqtt_host, a.mqtt_port, f"lt-{self.uuid}", keepalive=60,
                         will=(f"/iot_to_server/status/{self.uuid}", b"offline", 1, True),
                         on_message=self.on_message, stats=self.ctx.stats)
        await self.mqtt.connect()
        await self.mqtt.subscribe([(f"/server/{self.uuid}/#", 1)])
        self.mqtt.publish(f"/iot_to_server/status/{self.uuid}", json.dumps({"boot": self.boot}), qos=1, retain=True)

    # --- tráfico ---
    async def live_loop(self, rate):
        while not self.ctx.stop:
            await poisson(rate)
            if self.ctx.stop:
                break
            uid = random.choice(SENSORS)[0]
            # value = instante de envío (ms): el servidor lo reenvía tal cual a la app, que mide la latencia
            self.mqtt.publish(f"/{self.uuid}/sensor_data", json.dumps({"sensorTypeUid": uid, "value": str(now_ms())}), qos=2)
            self.ctx.inc("live_sent")
            if self.watched:  # alguna app la mira: debería llegarle (pérdidas exactas, no estimadas)
                self.ctx.inc("live_sent_watched")

    async def sample_loop(self, rate):
        while not self.ctx.stop:
            await poisson(rate)
            uid = random.choice(SENSORS)[0]
            self.samples[uid].append((now_ms(), random.uniform(0, 100)))

    def flush_samples(self):
        records = []
        n = 0
        first = self.seq[2]
        for uid, ss in self.samples.items():
            if not ss:
                continue
            records.append([uid, ss[0][0] % (2 ** 32), 1000, [v for _, v in ss]])
            n += len(ss)
            self.samples[uid] = []
        if not records:
            return
        self.seq[2] += len(records)
        env = [self.boot, 2, first, len(records), records]
        self.pending[2].append((first + len(records) - 1, time.perf_counter(), n))
        self.mqtt.publish(f"/iot_to_server/sensor_batch/{self.uuid}", cbor(env), qos=1)
        self.ctx.inc("samples_sent", n)
        self.ctx.inc("sensor_batches_sent")

    def send_log_batch(self, stream, recs):
        first = self.seq[stream]
        records = []
        for i, (lvl, tag, msg) in enumerate(recs):
            records.append([first + i, now_ms() % (2 ** 32), lvl, tag, msg])
        self.seq[stream] += len(records)
        env = [self.boot, stream, first, len(records), records]
        self.pending[stream].append((first + len(records) - 1, time.perf_counter(), len(records)))
        topic = "logs" if stream == 0 else "events"
        self.mqtt.publish(f"/iot_to_server/{topic}/{self.uuid}", cbor(env), qos=1)
        self.ctx.inc(f"{topic}_sent", len(records))

    async def log_loop(self, rate):
        while not self.ctx.stop:
            await poisson(rate)
            self.logs.append((random.choice([1, 2, 2, 3]), "loadtest",
                              f"lectura ADC canal={random.randint(0, 3)} valor={random.randint(0, 4095)} heap={random.randint(80000, 120000)}"))

    async def flush_loop(self, period, flush):
        await asyncio.sleep(random.uniform(0, period))  # desfasar placas
        while not self.ctx.stop:
            flush()
            await asyncio.sleep(period)
        # Sin volcado final: que todas las placas publicaran a la vez al parar sería una ráfaga que
        # no pasa en la realidad (y lo que no se envió tampoco cuenta como enviado).

    def flush_logs(self):
        while self.logs:
            batch, self.logs = self.logs[:32], self.logs[32:]  # kMaxBatchRecords
            self.send_log_batch(0, batch)

    async def event_loop(self, rate):
        while not self.ctx.stop:
            await poisson(rate)
            if self.ctx.stop:
                break
            self.send_log_batch(1, [(2, "health", f"heap={random.randint(80000, 120000)} rssi=-{random.randint(40, 90)} jfree=87")])

    async def run(self):
        a = self.ctx.a
        tasks = []
        if a.live_rate > 0:
            tasks.append(self.live_loop(a.live_rate))
        if a.sensor_rate > 0:
            tasks += [self.sample_loop(a.sensor_rate), self.flush_loop(a.batch_period, self.flush_samples)]
        if a.log_rate > 0:
            tasks += [self.log_loop(a.log_rate), self.flush_loop(a.log_period, self.flush_logs)]
        if a.event_rate > 0:
            tasks.append(self.event_loop(a.event_rate))
        await asyncio.gather(*tasks)


class App:
    """Un móvil con la app abierta: login JWT, MQTT con los sensores en vivo y el progreso de tareas,
    consultas periódicas y alguna tarea nueva."""

    def __init__(self, ctx, account, boards, idx):
        self.ctx, self.account, self.boards, self.idx = ctx, account, boards, idx
        self.uuid = f"lt-app-{ctx.run_id}-{idx}"
        self.token = None

    def on_message(self, topic, payload):
        c = self.ctx
        t = now_ms()
        if topic.endswith("/sensor_data"):
            m = json.loads(payload)
            c.inc("live_received")
            v = m.get("value", "")
            if v.isdigit():
                c.lat.add("vivo_placa_a_app", t - int(v))
        else:  # progreso de tarea (tarea conocida) o /newTasks (tarea que el servidor no tenía)
            c.inc("task_progress_received")
            txt = payload.decode(errors="replace")
            i = txt.find("lt:")
            if i >= 0:
                parts = txt[i:i + 60].split(":")
                if len(parts) >= 3 and parts[1] == str(c.run_id):
                    digits = "".join(ch for ch in parts[2] if ch.isdigit())
                    if digits:
                        c.lat.add("progreso_placa_a_app", t - int(digits))

    async def start(self, http_):
        st, raw, dt = await http_.call("POST", "/api/login", {
            "email": self.account["email"], "password": self.account["password"], "deviceUuid": self.uuid,
            "deviceToken": None, "deviceProperties": {}})
        self.ctx.lat.add("http_app_login", dt * 1000)
        if st != 200:
            self.ctx.inc(f"http_err_app_login_{st}")
            return False
        self.token = json.loads(raw).get("token")
        a = self.ctx.a
        self.mqtt = Mqtt(a.mqtt_host, a.mqtt_port, self.uuid, on_message=self.on_message, stats=self.ctx.stats)
        await self.mqtt.connect()
        subs = []
        for b in self.boards:
            subs += [(f"/server_to_app/{b['uuid']}/sensor_data", 0),
                     (f"/server_to_devices/{b['uuid']}/task_types/+/tasks/+/progress", 0),
                     (f"/{b['uuid']}/newTasks", 0)]
        for i in range(0, len(subs), 50):
            await self.mqtt.subscribe(subs[i:i + 50])
        return True

    async def heartbeat_loop(self):
        # PR #60: el servidor solo reenvía los sensores de las placas que alguien mira
        while not self.ctx.stop:
            for b in self.boards:
                self.mqtt.publish(f"/app_to_server/{b['uuid']}/sensor_interest", b"1", qos=0)
            await asyncio.sleep(20)

    async def poll_loop(self, http_):
        a = self.ctx.a
        await asyncio.sleep(random.uniform(0, a.app_poll_period))
        while not self.ctx.stop:
            b = random.choice(self.boards)
            for name, path in (("http_task_configuration", f"/taskConfiguration/{b['uuid']}"),
                               ("http_task_history", f"/taskStateInfoHistory/{b['uuid']}?limit=50"),
                               ("http_feature_flags", "/api/feature_flags")):
                try:
                    st, raw, dt = await http_.call("GET", path, token=self.token, timeout=30)
                    self.ctx.lat.add(name, dt * 1000)
                    if st >= 500:
                        self.ctx.inc(f"http_err_{name}_{st}")
                except Exception as e:
                    self.ctx.inc(f"http_exc_{name}")
            await asyncio.sleep(a.app_poll_period)

    async def task_loop(self, http_):
        a = self.ctx.a
        rate = len(self.boards) / a.task_period  # una tarea por placa cada task_period s, de media
        while not self.ctx.stop:
            await poisson(rate)
            if self.ctx.stop:
                break
            b = random.choice(self.boards)
            try:
                st, raw, dt = await http_.call("POST", "/api/add_task", {
                    "deviceUuid": b["uuid"], "taskTypeUid": str(TASK_TYPE_UID),
                    "parametersValues": {str(TASK_PARAM_UID): str(now_ms())}}, token=self.token, timeout=30)
                self.ctx.lat.add("http_add_task", dt * 1000)
                self.ctx.inc("tasks_created")
                if st != 200:
                    self.ctx.inc(f"http_err_add_task_{st}")
            except Exception:
                self.ctx.inc("http_exc_add_task")

    async def run(self, http_):
        await asyncio.gather(self.heartbeat_loop(), self.poll_loop(http_), self.task_loop(http_))


async def scrape_metrics(ctx, http_, out):
    """Heap, hilos y CPU de la JVM desde /metrics (Micrometer), cada 5 s."""
    while not ctx.stop:
        try:
            st, raw, _ = await http_.call("GET", "/metrics", timeout=10)
            heap = nonheap = threads = cpu = 0.0
            for line in raw.decode().splitlines():
                if line.startswith("jvm_memory_used_bytes{"):
                    v = float(line.rsplit(" ", 1)[1])
                    if 'area="heap"' in line:
                        heap += v
                    else:
                        nonheap += v
                elif line.startswith("jvm_threads_live_threads"):
                    threads = float(line.rsplit(" ", 1)[1])
                elif line.startswith("process_cpu_usage"):
                    cpu = float(line.rsplit(" ", 1)[1])
            out.append({"t": round(time.time()), "heap_mb": round(heap / 2**20, 1),
                        "nonheap_mb": round(nonheap / 2**20, 1), "threads": int(threads), "jvm_cpu": round(cpu, 3)})
        except Exception:
            out.append({"t": round(time.time()), "error": True})
        await asyncio.sleep(5)


async def cmd_run(a):
    with open(a.state) as f:
        state = json.load(f)
    boards_info = state["boards"][:a.boards]
    if len(boards_info) < a.boards:
        sys.exit(f"--state solo tiene {len(boards_info)} placas registradas")
    ctx = Ctx(a)
    http_ = Http(a.http, a.http_threads)
    base_boot = (a.run_id % 400000) * 10000  # único por ejecución: nada se descarta como duplicado
    boards = [Board(ctx, b, base_boot + i) for i, b in enumerate(boards_info)]

    # 1) arranque de las placas: login IoT + declarar sensores/tareas + MQTT, escalonado como un
    #    reinicio real (--ramp segundos). Así se mide también la tormenta de arranque.
    t0 = time.time()
    sem = asyncio.Semaphore(a.http_threads)

    async def boot(b, delay):
        await asyncio.sleep(delay)
        try:
            async with sem:
                if a.login:
                    await b.login(http_)
            await b.connect()
        except Exception as e:  # una placa que no llega a conectar se cuenta, no tumba la prueba
            ctx.inc("boot_errors")
            ctx.stats.setdefault("boot_error_samples", [])
            if len(ctx.stats["boot_error_samples"]) < 5:
                ctx.stats["boot_error_samples"].append(repr(e)[:160])
            if b.mqtt:
                await b.mqtt.close(graceful=False)
            b.mqtt = None

    await asyncio.gather(*(boot(b, a.ramp * i / max(1, len(boards))) for i, b in enumerate(boards)))
    boot_s = time.time() - t0
    boards = [b for b in boards if b.mqtt and not b.mqtt.closed]
    ctx.stats["boards_connected"] = len(boards)

    # 2) apps: una por cuenta (hasta --apps), cada una mira las placas de su cuenta
    by_acc = {}
    for b in boards_info:
        by_acc.setdefault(b["account"], []).append(b)
    apps = []
    for i, acc in enumerate(state["accounts"][:a.apps]):
        if acc["email"] in by_acc:
            app = App(ctx, acc, by_acc[acc["email"]], i)
            try:
                if await app.start(http_):
                    apps.append(app)
            except Exception as e:
                ctx.inc("app_start_errors")
                ctx.stats.setdefault("boot_error_samples", []).append("app: " + repr(e)[:160])
    watched = {b["uuid"] for app in apps for b in app.boards}
    for b in boards:
        b.watched = b.uuid in watched

    metrics = []
    ctx.stats["boot_seconds"] = round(boot_s, 1)
    t_start = time.time()
    runners = [asyncio.create_task(b.run()) for b in boards]
    runners += [asyncio.create_task(app.run(http_)) for app in apps]
    runners.append(asyncio.create_task(scrape_metrics(ctx, http_, metrics)))

    # live_sent solo cuenta para pérdidas si alguna app mira esa placa
    await asyncio.sleep(a.duration)
    ctx.stop = True
    await asyncio.sleep(a.drain)  # margen para que lleguen los últimos acks
    for r in runners:
        r.cancel()
    unacked = {s: sum(n for b in boards for _, _, n in b.pending[i]) for s, i in (("logs", 0), ("events", 1), ("data", 2))}
    inflight = sum(b.mqtt.inflight for b in boards if b.mqtt)
    for b in boards:
        await b.mqtt.close()
    for app in apps:
        await app.mqtt.close()

    live_watched_ratio = len(watched) / max(1, len(boards))
    res = {
        "run_id": a.run_id, "boards": a.boards, "apps": len(apps), "duration_s": a.duration,
        "rates_por_placa": {"live": a.live_rate, "muestras": a.sensor_rate, "batch_period": a.batch_period,
                            "logs": a.log_rate, "log_period": a.log_period, "events": a.event_rate,
                            "task_period": a.task_period},
        "boot_base": base_boot, "measured_s": round(time.time() - t_start - a.drain, 1),
        "steady_epoch": [round(t_start), round(t_start + a.duration)],  # sin la tormenta de arranque
        "stats": ctx.stats, "unacked": unacked, "mqtt_inflight_end": inflight,
        "live_watched_ratio": round(live_watched_ratio, 3),
        "latency_ms": ctx.lat.summary(), "jvm": metrics, "acks_raw": ctx.raw,
    }
    with open(a.out, "w") as f:
        json.dump(res, f, indent=1)
    s = ctx.stats
    print(json.dumps({"boards": a.boards, "samples_sent": s.get("samples_sent", 0), "acked_data": s.get("acked_data", 0),
                      "logs_sent": s.get("logs_sent", 0), "acked_logs": s.get("acked_logs", 0),
                      "unacked": unacked, "p95": {k: v["p95"] for k, v in res["latency_ms"].items()}}))
    http_.pool.shutdown(wait=False)


# ----------------------------------------------------------------------------------------------
# heavy: consultas pesadas de historial
# ----------------------------------------------------------------------------------------------


async def cmd_heavy(a):
    http_ = Http(a.http, 8)
    lat = Lat()
    st, raw, _ = await http_.call("POST", "/api/login", {
        "email": a.admin_email, "password": a.admin_password, "deviceUuid": f"lt-admin-{a.run_id}",
        "deviceToken": None, "deviceProperties": {}})
    if st != 200:
        sys.exit(f"login admin -> {st} {raw[:200]!r}")
    token = json.loads(raw)["token"]
    sizes = {}
    queries = [
        ("taskConfiguration_historial_grande", f"/taskConfiguration/{a.heavy_device}"),
        ("taskStateInfoHistory_limit_1000", f"/taskStateInfoHistory/{a.heavy_device}?limit=1000"),
        ("taskStateInfoHistoryCount", f"/taskStateInfoHistoryCount/{a.heavy_device}"),
        ("admin_logs_limit_1000", "/api/admin/logs?limit=1000"),
        ("admin_logs_busqueda_texto", "/api/admin/logs?limit=200&q=canal%3D1"),
        ("app_login_cuenta_grande", None),
    ]
    for _ in range(a.repeat):
        for name, path in queries:
            if path is None:
                st, raw, dt = await http_.call("POST", "/api/login", {
                    "email": a.admin_email, "password": a.admin_password, "deviceUuid": f"lt-admin-{a.run_id}-x",
                    "deviceToken": None, "deviceProperties": {}})
            else:
                st, raw, dt = await http_.call("GET", path, token=token, timeout=120)
            lat.add(name, dt * 1000)
            sizes[name] = {"status": st, "bytes": len(raw)}
    # concurrencia: varias consultas pesadas a la vez mientras la carga sigue
    t0 = time.perf_counter()
    rs = await asyncio.gather(*(http_.call("GET", f"/taskConfiguration/{a.heavy_device}", token=token, timeout=120)
                                for _ in range(a.concurrent)))
    res = {"latency_ms": lat.summary(), "sizes": sizes,
           "concurrentes": {"n": a.concurrent, "total_s": round(time.perf_counter() - t0, 2),
                            "status": sorted({r[0] for r in rs})}}
    with open(a.out, "w") as f:
        json.dump(res, f, indent=1)
    print(json.dumps({k: (v["p50"], v["max"]) for k, v in res["latency_ms"].items()}))
    http_.pool.shutdown(wait=False)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("cmd", choices=["setup", "run", "heavy"])
    p.add_argument("--http", default="http://server:8090")
    p.add_argument("--mqtt", default="mosquitto:1883")
    p.add_argument("--state", default="/out/state.json")
    p.add_argument("--out", default="/out/result.json")
    p.add_argument("--tag", default="t", help="prefijo de cuentas/placas (setup)")
    p.add_argument("--boards", type=int, default=10)
    p.add_argument("--boards-per-account", type=int, default=10)
    p.add_argument("--apps", type=int, default=5, help="apps abiertas (una por cuenta, como máximo)")
    p.add_argument("--duration", type=int, default=300)
    p.add_argument("--drain", type=int, default=20, help="s de margen al final para los últimos acks")
    p.add_argument("--ramp", type=float, default=10, help="s para arrancar todas las placas")
    p.add_argument("--no-login", dest="login", action="store_false", help="no hacer login IoT al arrancar")
    # Ritmos por placa. Por defecto: ~16 000 lecturas/día (0,19/s) guardadas por lotes, las mismas
    # en vivo, logs y eventos de un día normal y una tarea cada 15 min.
    p.add_argument("--live-rate", type=float, default=0.19, help="lecturas en vivo /s (/<uuid>/sensor_data)")
    p.add_argument("--sensor-rate", type=float, default=0.19, help="muestras guardadas /s (sensor_batch)")
    p.add_argument("--batch-period", type=float, default=60, help="s entre lotes de sensores")
    p.add_argument("--log-rate", type=float, default=0.05, help="líneas de log /s")
    p.add_argument("--log-period", type=float, default=10, help="s entre lotes de logs")
    p.add_argument("--event-rate", type=float, default=1 / 300, help="eventos /s")
    p.add_argument("--task-period", type=float, default=900, help="s entre tareas por placa (media)")
    p.add_argument("--app-poll-period", type=float, default=30, help="s entre consultas de cada app")
    p.add_argument("--http-threads", type=int, default=16)
    p.add_argument("--run-id", type=int, default=int(time.time()))
    p.add_argument("--admin-email", default="lt-t-0@loadtest.local")
    p.add_argument("--admin-password", default="loadtest-pass-123")
    p.add_argument("--heavy-device", default="lt-t-board-00000")
    p.add_argument("--repeat", type=int, default=3)
    p.add_argument("--concurrent", type=int, default=4)
    a = p.parse_args()
    a.mqtt_host, a.mqtt_port = a.mqtt.split(":")[0], int(a.mqtt.split(":")[1])
    asyncio.run({"setup": cmd_setup, "run": cmd_run, "heavy": cmd_heavy}[a.cmd](a))


if __name__ == "__main__":
    main()
