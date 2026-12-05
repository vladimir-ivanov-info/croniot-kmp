#!/usr/bin/env bash
# Prueba local de los tres modos de MQTT_AUTH_MODE con un Mosquitto de Docker real.
# Uso: deploy/mosquitto/test-acl.sh      (necesita docker; no toca el VPS ni deploy/mosquitto/auth)
set -uo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
IMG=eclipse-mosquitto:2
NAME=croniot-mq-acltest-$$
WORK=$(mktemp -d)
DEV_A=11111111-aaaa-aaaa-aaaa-111111111111
DEV_B=22222222-bbbb-bbbb-bbbb-222222222222
fail=0

cleanup() { docker rm -f "$NAME" >/dev/null 2>&1; docker run --rm -v "$WORK:/w" --entrypoint rm "$IMG" -rf /w/auth >/dev/null 2>&1; rm -rf "$WORK"; }
trap cleanup EXIT

# Fabrica un passwd de prueba con el mismo mecanismo que mqtt-users.sh (hash con mosquitto_passwd).
mkdir -p "$WORK/auth"
printf 'croniot-server:pw-server\ncroniot-app:pw-app\n%s:tok-a\n%s:tok-b\ntest-observer:pw-observer\n' "$DEV_A" "$DEV_B" > "$WORK/auth/passwd"

# Mosquitto concede las suscripciones aunque la ACL no las permita (SUBACK 0) y simplemente no
# entrega los mensajes, así que las pruebas miran QUÉ LLEGA, no el código de respuesta. Para eso
# hay un usuario `test-observer` (solo en la copia de pruebas de la ACL) que lee y escribe todo.
mkdir -p "$WORK/conf"
cp "$HERE"/mosquitto.conf "$HERE"/entrypoint.sh "$HERE"/acl.users "$HERE"/acl.anonymous "$WORK/conf/"
printf '\nuser test-observer\ntopic readwrite #\n' >> "$WORK/conf/acl.users"
docker run --rm -v "$WORK/auth:/a" --entrypoint mosquitto_passwd "$IMG" -U /a/passwd >/dev/null 2>&1

start() { # $1 = modo
  docker rm -f "$NAME" >/dev/null 2>&1
  docker run -d --name "$NAME" -e MQTT_AUTH_MODE="$1" -v "$WORK/conf:/mosquitto/config:ro" \
    -v "$WORK/auth:/mosquitto/auth" --entrypoint /bin/sh "$IMG" /mosquitto/config/entrypoint.sh >/dev/null
  sleep 2
}
cli() { docker run --rm --network "container:$NAME" --entrypoint "$1" "$IMG" "${@:2}"; }
obs() { cli "$1" -V mqttv5 -u test-observer -P pw-observer "${@:2}"; }

# can_sub <usuario> <contraseña> <filtro>: ¿recibe ese usuario lo que se publica en el filtro?
can_sub() {
  local auth=(); [[ -n "$1" ]] && auth=(-u "$1" -P "$2")
  local topic=${3//[+#]/x} out="$WORK/got"; rm -f "$out"
  cli mosquitto_sub -V mqttv5 "${auth[@]}" -t "$3" -W 4 -C 1 > "$out" 2>/dev/null &
  local pid=$!; sleep 1.5
  obs mosquitto_pub -t "$topic" -m probe -q 1 >/dev/null 2>&1
  wait $pid 2>/dev/null; grep -q probe "$out"
}
# can_pub <usuario> <contraseña> <tema>: ¿llega lo que publica ese usuario?
can_pub() {
  local auth=(); [[ -n "$1" ]] && auth=(-u "$1" -P "$2")
  local out="$WORK/got"; rm -f "$out"
  obs mosquitto_sub -t "$3" -W 4 -C 1 > "$out" 2>/dev/null &
  local pid=$!; sleep 1.5
  cli mosquitto_pub -V mqttv5 "${auth[@]}" -t "$3" -m probe -q 1 >/dev/null 2>&1
  wait $pid 2>/dev/null; grep -q probe "$out"
}
conn_ok() { # ¿se acepta la conexión? (CONNACK distinto de "not authorized")
  local auth=(); [[ -n "$1" ]] && auth=(-u "$1" -P "$2")
  cli mosquitto_pub -V mqttv5 "${auth[@]}" -t "/$DEV_A/sensor_data" -m x -q 1 >/dev/null 2>"$WORK/err"
}

expect() { # <esperado: ok|no> <descripción> <comando...>
  local want=$1 desc=$2; shift 2
  if "$@"; then got=ok; else got=no; fi
  if [[ $got == "$want" ]]; then echo "  OK   $desc"; else echo "  FALLO $desc (esperado $want, obtenido $got)"; fail=1; fi
}

echo "== open: igual que antes (anónimo, sin ACL)"
start open
expect ok "anónimo publica en el tema de otro dispositivo" can_pub "" "" "/$DEV_B/sensor_data"
expect ok "anónimo lee /iot_to_server/#"                   can_sub "" "" "/iot_to_server/#"
expect ok "usuario con contraseña cualquiera también entra" can_pub "$DEV_A" cualquiera "/$DEV_A/sensor_data"

echo "== mixed: anónimo legado + ACL para los autenticados"
start mixed
expect ok "anónimo (firmware viejo) publica en /<uuid>/sensor_data"  can_pub "" "" "/$DEV_A/sensor_data"
expect ok "anónimo lee /server/<uuid>/ack"                           can_sub "" "" "/server/$DEV_A/ack"
expect no "usuario con contraseña incorrecta no conecta"             conn_ok "$DEV_A" mala
expect ok "dispositivo A publica /<A>/sensor_data"                   can_pub "$DEV_A" tok-a "/$DEV_A/sensor_data"
expect ok "dispositivo A publica /iot_to_server/logs/<A>"            can_pub "$DEV_A" tok-a "/iot_to_server/logs/$DEV_A"
expect ok "dispositivo A publica su LWT /iot_to_server/status/<A>"   can_pub "$DEV_A" tok-a "/iot_to_server/status/$DEV_A"
expect no "dispositivo A NO publica /<B>/sensor_data"                can_pub "$DEV_A" tok-a "/$DEV_B/sensor_data"
expect no "dispositivo A NO publica /iot_to_server/logs/<B>"         can_pub "$DEV_A" tok-a "/iot_to_server/logs/$DEV_B"
expect no "dispositivo A NO suplanta el status de B"                 can_pub "$DEV_A" tok-a "/iot_to_server/status/$DEV_B"
expect ok "dispositivo A lee /server/<A>/ota"                        can_sub "$DEV_A" tok-a "/server/$DEV_A/ota"
expect ok "dispositivo A lee /server/<A>/task_type/3"                can_sub "$DEV_A" tok-a "/server/$DEV_A/task_type/3"
expect no "dispositivo A NO lee /server/<B>/ota"                     can_sub "$DEV_A" tok-a "/server/$DEV_B/ota"
expect no "dispositivo A NO lee /iot_to_server/#"                    can_sub "$DEV_A" tok-a "/iot_to_server/#"
expect no "dispositivo A NO lee /server_to_app/#"                    can_sub "$DEV_A" tok-a "/server_to_app/#"
expect no "dispositivo A NO publica en /server/<A>/ota"              can_pub "$DEV_A" tok-a "/server/$DEV_A/ota"
expect no "dispositivo A NO lee todo (#)"                            can_sub "$DEV_A" tok-a "#"

echo "== enforced: solo autenticados, con ACL"
start enforced
expect no "anónimo no conecta"                                       conn_ok "" ""
expect no "contraseña incorrecta no conecta"                         conn_ok "$DEV_A" mala
expect ok "dispositivo A publica /<A>/sensor_data"                   can_pub "$DEV_A" tok-a "/$DEV_A/sensor_data"
expect no "dispositivo A NO publica /<B>/sensor_data"                can_pub "$DEV_A" tok-a "/$DEV_B/sensor_data"
expect no "dispositivo A NO lee /server/<B>/ota"                     can_sub "$DEV_A" tok-a "/server/$DEV_B/ota"
expect ok "servidor lee /+/sensor_data"                              can_sub croniot-server pw-server "/+/sensor_data"
expect ok "servidor lee /iot_to_server/logs/+"                       can_sub croniot-server pw-server "/iot_to_server/logs/+"
expect ok "servidor publica /server/<A>/ota"                         can_pub croniot-server pw-server "/server/$DEV_A/ota"
expect ok "servidor publica /server_to_app/<A>/sensor_data"          can_pub croniot-server pw-server "/server_to_app/$DEV_A/sensor_data"
expect ok "servidor publica /server_to_devices/<A>/task_types/1/tasks/2/progress" \
                                                                     can_pub croniot-server pw-server "/server_to_devices/$DEV_A/task_types/1/tasks/2/progress"
expect ok "servidor publica /<A>/newTasks"                           can_pub croniot-server pw-server "/$DEV_A/newTasks"
expect ok "servidor publica /server/feature_flags/x"                 can_pub croniot-server pw-server "/server/feature_flags/x"
expect no "servidor NO publica en /iot_to_server/ (eso es de los dispositivos)" can_pub croniot-server pw-server "/iot_to_server/logs/$DEV_A"
expect ok "app lee /server_to_app/<A>/sensor_data"                   can_sub croniot-app pw-app "/server_to_app/$DEV_A/sensor_data"
expect ok "app lee /<A>/newTasks"                                    can_sub croniot-app pw-app "/$DEV_A/newTasks"
expect ok "app lee /server_to_devices/<A>/task_types/+/tasks/+/progress" \
                                                                     can_sub croniot-app pw-app "/server_to_devices/$DEV_A/task_types/+/tasks/+/progress"
expect ok "app lee /server/feature_flags/+"                          can_sub croniot-app pw-app "/server/feature_flags/+"
expect no "app NO lee /iot_to_server/#"                              can_sub croniot-app pw-app "/iot_to_server/#"
expect no "app NO lee /server/<A>/ota"                               can_sub croniot-app pw-app "/server/$DEV_A/ota"
expect no "app NO publica en /server/<A>/ota"                        can_pub croniot-app pw-app "/server/$DEV_A/ota"
expect no "app NO publica /<A>/newTasks"                             can_pub croniot-app pw-app "/$DEV_A/newTasks"

echo "== enforced sin passwd: el broker se niega a arrancar (no deja a todos fuera en silencio)"
mkdir -p "$WORK/empty"   # directorio nuevo: el passwd anterior es del uid 1883 y el host no puede vaciarlo
docker rm -f "$NAME" >/dev/null 2>&1
if docker run --rm -e MQTT_AUTH_MODE=enforced -v "$WORK/conf:/mosquitto/config:ro" -v "$WORK/empty:/mosquitto/auth" \
     --entrypoint /bin/sh "$IMG" /mosquitto/config/entrypoint.sh >/dev/null 2>&1; then
  echo "  FALLO arrancó con passwd vacío"; fail=1
else echo "  OK   no arranca con passwd vacío"; fi

[[ $fail -eq 0 ]] && echo "TODO OK" || { echo "HAY FALLOS"; exit 1; }
