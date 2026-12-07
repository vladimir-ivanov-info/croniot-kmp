#!/usr/bin/env bash
# Gestión de usuarios MQTT de Mosquitto en el VPS. Se ejecuta desde /opt/croniot (donde está el
# docker-compose.yml y el .env). El fichero de contraseñas es mosquitto/auth/passwd: contiene solo
# hashes, está fuera de git y las contraseñas nunca pasan por la línea de comandos de este script.
#
#   mqtt-users.sh add <usuario>        Crea/rota la contraseña. Usa $MQTT_PASSWORD o genera una al
#                                      azar y la imprime UNA vez por stdout.
#   mqtt-users.sh remove <usuario>     Revoca un usuario (sus conexiones siguen hasta reconectar).
#   mqtt-users.sh list                 Lista los usuarios (sin hashes).
#   mqtt-users.sh sync-devices         Un usuario por dispositivo registrado: usuario = uuid,
#                                      contraseña = device_token de Postgres (la misma que el
#                                      dispositivo ya guarda tras registrarse).
#   mqtt-users.sh reload               SIGHUP: Mosquitto relee passwd sin cortar conexiones.
#
# Usuarios reservados: croniot-server y croniot-app (ver acl.users). Los dispositivos no pueden
# llamarse `croniot-*`, y el nombre solo admite [A-Za-z0-9._-] para que no cuele un comodín MQTT
# en `%u` de la ACL.
set -euo pipefail

cd "${CRONIOT_DIR:-$PWD}"
COMPOSE=(docker compose)
AUTH_DIR=/mosquitto/auth
PASSWD=$AUTH_DIR/passwd

valid_name() { [[ "$1" =~ ^[A-Za-z0-9._-]{1,128}$ ]]; }

# Ejecuta un snippet de sh dentro de la imagen de Mosquitto (funcione o no el broker).
in_broker() {
  "${COMPOSE[@]}" run --rm -T --no-deps --entrypoint sh mosquitto -c "$1"
}

# Lee `usuario:contraseña` por stdin, reemplaza esas entradas y deja el fichero hasheado.
# OJO: `mosquitto_passwd -U` vuelve a hashear las líneas que ya lo están (las estropea), así que
# solo se le pasa un fichero temporal con las entradas NUEVAS y luego se añade al passwd.
upsert_stdin() {
  in_broker "
    set -e
    mkdir -p $AUTH_DIR; touch $PASSWD
    cat > /tmp/new
    cut -d: -f1 /tmp/new | while read -r u; do mosquitto_passwd -D $PASSWD \"\$u\" >/dev/null 2>&1 || true; done
    mosquitto_passwd -U /tmp/new >/dev/null 2>&1
    cat /tmp/new >> $PASSWD
    chown 1883:1883 $PASSWD; chmod 0600 $PASSWD
    rm -f /tmp/new"
}

random_password() { head -c 24 /dev/urandom | base64 | tr -d '/+=\n' | head -c 32; }

case "${1:-}" in
  add)
    user="${2:?uso: mqtt-users.sh add <usuario>}"
    valid_name "$user" || { echo "Nombre de usuario no válido: $user" >&2; exit 1; }
    pw="${MQTT_PASSWORD:-}"; generated=0
    [[ -n "$pw" ]] || { pw=$(random_password); generated=1; }
    printf '%s:%s\n' "$user" "$pw" | upsert_stdin
    [[ $generated -eq 1 ]] && { echo "Contraseña generada para $user (guárdala, no se puede recuperar):" >&2; echo "$pw"; }
    echo "Usuario $user actualizado. Ejecuta: $0 reload" >&2
    ;;
  remove)
    user="${2:?uso: mqtt-users.sh remove <usuario>}"
    valid_name "$user" || { echo "Nombre de usuario no válido: $user" >&2; exit 1; }
    in_broker "mosquitto_passwd -D $PASSWD '$user'"
    echo "Usuario $user eliminado. Ejecuta: $0 reload" >&2
    ;;
  list)
    in_broker "cut -d: -f1 $PASSWD"
    ;;
  sync-devices)
    set -a; [[ -f .env ]] && . ./.env; set +a
    n=0
    rows=$("${COMPOSE[@]}" exec -T db psql -U "${POSTGRES_USER:?}" -d "${POSTGRES_DB:?}" -At -F ' ' \
      -c "SELECT d.uuid, t.token FROM device d JOIN device_token t ON t.device = d.id")
    lines=""
    while read -r uuid token; do
      [[ -n "$uuid" && -n "$token" ]] || continue
      if ! valid_name "$uuid" || [[ "$uuid" == croniot-* ]] || [[ "$token" == *:* ]]; then
        echo "Aviso: dispositivo omitido (uuid/token con formato no válido): $uuid" >&2; continue
      fi
      lines+="$uuid:$token"$'\n'; n=$((n + 1))
    done <<< "$rows"
    [[ $n -gt 0 ]] || { echo "No hay dispositivos que sincronizar." >&2; exit 0; }
    printf '%s' "$lines" | upsert_stdin
    echo "$n dispositivos sincronizados. Ejecuta: $0 reload" >&2
    ;;
  reload)
    "${COMPOSE[@]}" kill -s SIGHUP mosquitto
    ;;
  *)
    sed -n '2,17p' "$0" | sed 's/^# \{0,1\}//'; exit 1
    ;;
esac
