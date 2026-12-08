#!/usr/bin/env python3
"""Resume deploy/loadtest/out/<perfil>/ en tablas Markdown (lo usa run.sh al final)."""
import csv
import glob
import json
import os
import re
import statistics
import sys

UNITS = {"B": 1 / 2**20, "KiB": 1 / 1024, "kB": 1 / 1024, "MiB": 1, "MB": 1, "GiB": 1024, "GB": 1024}


def mib(s):
    m = re.match(r"([\d.]+)\s*([A-Za-z]+)", s.strip())
    return float(m.group(1)) * UNITS[m.group(2)] if m else 0.0


def load_stats(path):
    """{servicio: [(t, cpu%, MiB)]} a partir de las líneas `t;nombre;cpu%;usado / límite`."""
    out = {}
    if not os.path.exists(path):
        return out
    for row in csv.reader(open(path), delimiter=";"):
        if len(row) < 4:
            continue
        t, name, cpu, mem = row[:4]
        svc = next((s for s in ("server", "db", "mosquitto") if f"-{s}-" in name), name)
        try:
            out.setdefault(svc, []).append((int(t), float(cpu.rstrip("%")), mib(mem.split("/")[0])))
        except ValueError:
            pass
    return out


def cpu_total(stats):
    by_t = {}
    for rows in stats.values():
        for t, c, _ in rows:
            by_t[t] = by_t.get(t, 0) + c
    v = list(by_t.values())
    return (round(statistics.mean(v)), round(max(v))) if v else (None, None)


def mem(stats, svc):
    v = [m for _, _, m in stats.get(svc, [])]
    return (round(statistics.median(v)), round(max(v))) if v else (None, None)


def lat(r, k):
    v = r["latency_ms"].get(k)
    return f"{v['p50']:.0f} / {v['p95']:.0f}" if v else "–"


def pct_lost(sent, got):
    if not sent:
        return "–"
    lost = max(0, sent - got)
    return f"{lost} ({100 * lost / sent:.2f} %)"


def main(d):
    prof = os.path.basename(d.rstrip("/"))
    print(f"## Perfil `{prof}`\n")
    cold = json.load(open(f"{d}/cold.json")) if os.path.exists(f"{d}/cold.json") else {}
    seed = json.load(open(f"{d}/seed.json")) if os.path.exists(f"{d}/seed.json") else {}
    idle = load_stats(f"{d}/stats-idle.csv")
    print(f"- Arranque en frío: stack completo con BD vacía {cold.get('stack_frio_s', 0):.1f} s; "
          f"solo el servidor con la BD llena {cold.get('servidor_frio_s', 0):.1f} s.")
    print(f"- BD sembrada: {seed.get('db_bytes', 0) / 2**20:.0f} MiB en {seed.get('seed_s', '?')} s.")
    print(f"- En reposo (MiB, mediana): servidor {mem(idle, 'server')[0]}, Postgres {mem(idle, 'db')[0]}, "
          f"Mosquitto {mem(idle, 'mosquitto')[0]}; CPU media {cpu_total(idle)[0]} %.\n")

    runs = sorted(glob.glob(f"{d}/run-[0-9]*.json"), key=lambda p: int(re.search(r"run-(\d+)", p).group(1)))
    print("| Placas | RAM servidor med/máx | RAM Postgres med/máx | RAM Mosquitto máx | RAM total máx | Heap máx | Hilos | "
          "CPU media/máx (tramo estable) | MQTT→BD lotes sensores p50/p95 | MQTT→BD logs p50/p95 | Vivo placa→app p50/p95 | "
          "Progreso tarea placa→app p50/p95 | Orden app→placa p50/p95 | API p50/p95 (peor) | Pérdidas muestras | Pérdidas logs | Pérdidas vivo |")
    print("|" + "---|" * 17)
    for p in runs:
        n = re.search(r"run-(\d+)", p).group(1)
        r = json.load(open(p))
        st = load_stats(f"{d}/stats-{n}.csv")
        # RAM y CPU solo del tramo estable (sin la tormenta de logins del arranque, que va aparte)
        t0, t1 = r.get("steady_epoch") or (0, 0)
        if not t0 and st:  # resultados antiguos: el muestreo acaba `drain` s después del tramo
            end = max(t for rows in st.values() for t, _, _ in rows)
            t0, t1 = end - r["duration_s"] - 20, end - 20
        st = {k: [x for x in v if t0 <= x[0] <= t1] for k, v in st.items()}
        db = json.load(open(f"{d}/db-{n}.json")) if os.path.exists(f"{d}/db-{n}.json") else {}
        s = r["stats"]
        jvm = [x for x in r["jvm"] if "heap_mb" in x]
        heap = max((x["heap_mb"] for x in jvm), default=0)
        thr = max((x["threads"] for x in jvm), default=0)
        totals = {}
        for svc, rows in st.items():
            for t, _, m in rows:
                totals[t] = totals.get(t, 0) + m
        api = [(k, v) for k, v in r["latency_ms"].items()
               if k.startswith("http_") and k not in ("http_iot_login", "http_register_sensor_type",
                                                       "http_register_task_type", "http_app_login")]
        worst = max(api, key=lambda kv: kv[1]["p95"] or 0) if api else None
        live_exp = s.get("live_sent_watched", s.get("live_sent", 0) * r.get("live_watched_ratio", 1))
        api_txt = f"{worst[1]['p50']:.0f} / {worst[1]['p95']:.0f} ({worst[0][5:]})" if worst else "–"
        print(f"| {n} | {mem(st, 'server')[0]} / {mem(st, 'server')[1]} | {mem(st, 'db')[0]} / {mem(st, 'db')[1]} | "
              f"{mem(st, 'mosquitto')[1]} | {round(max(totals.values())) if totals else '–'} | {heap:.0f} | {thr} | "
              f"{cpu_total(st)[0]} / {cpu_total(st)[1]} % | {lat(r, 'mqtt_bd_data')} | {lat(r, 'mqtt_bd_logs')} | "
              f"{lat(r, 'vivo_placa_a_app')} | {lat(r, 'progreso_placa_a_app')} | {lat(r, 'tarea_app_a_placa')} | "
              f"{api_txt} | "
              f"{pct_lost(s.get('samples_sent', 0), db.get('sensor_rows', 0))} | "
              f"{pct_lost(s.get('logs_sent', 0), db.get('log_rows', 0))} | "
              f"{pct_lost(round(live_exp), s.get('live_received', 0))} |")
    print()
    for p in runs:
        n = re.search(r"run-(\d+)", p).group(1)
        r = json.load(open(p))
        extra = {k: v for k, v in r["stats"].items() if k.startswith(("http_err", "http_exc", "mqtt_disc", "handler", "publish_on"))}
        print(f"- {n} placas: arranque de todas (login + MQTT) {r['stats'].get('boot_seconds')} s; "
              f"sin ack al final {r['unacked']}; tareas creadas {r['stats'].get('tasks_created', 0)}, "
              f"órdenes recibidas {r['stats'].get('task_cmds_received', 0)}; login IoT p95 "
              f"{r['latency_ms'].get('http_iot_login', {}).get('p95')} ms"
              + (f"; incidencias {extra}" if extra else ""))
    if os.path.exists(f"{d}/heavy.json"):
        h = json.load(open(f"{d}/heavy.json"))
        st = load_stats(f"{d}/stats-heavy.csv")
        print("\n**Consultas pesadas** (con carga de fondo; ms p50 / máx; tamaño de la respuesta):\n")
        for k, v in h["latency_ms"].items():
            print(f"- `{k}`: {v['p50']:.0f} / {v['max']:.0f} ms, {h['sizes'][k]['bytes'] / 1024:.0f} KiB (HTTP {h['sizes'][k]['status']})")
        c = h["concurrentes"]
        print(f"- {c['n']} `taskConfiguration` a la vez: {c['total_s']} s en total (HTTP {c['status']})")
        print(f"- RAM máx durante las consultas: servidor {mem(st, 'server')[1]} MiB, Postgres {mem(st, 'db')[1]} MiB")
    for f in ("oom.txt",):
        if os.path.exists(f"{d}/{f}"):
            print("\n```\n" + open(f"{d}/{f}").read().strip() + "\n```")


if __name__ == "__main__":
    main(sys.argv[1])
