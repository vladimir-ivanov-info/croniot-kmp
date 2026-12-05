#!/bin/sh
# Arranque de Mosquitto con la autenticación elegida por MQTT_AUTH_MODE:
#
#   open      (por defecto) Como antes de la PR: anónimo permitido, sin ACL. Los usuarios y
#             contraseñas que se envíen se aceptan sin comprobar.
#   mixed     Transición: anónimo permitido con acceso total (firmware viejo), pero quien se
#             conecta CON usuario queda sujeto a la ACL y debe tener contraseña correcta.
#   enforced  Solo usuarios autenticados, con ACL. Un cliente sin usuario no conecta.
#
# Los ficheros se leen de /mosquitto/config (en git) y /mosquitto/auth (passwd, fuera de git).
set -eu

MODE="${MQTT_AUTH_MODE:-open}"
CFG=/mosquitto/config
AUTH=/mosquitto/auth
RUN=/mosquitto/run
mkdir -p "$RUN"

cp "$CFG/mosquitto.conf" "$RUN/mosquitto.conf"

case "$MODE" in
  open)
    echo "allow_anonymous true" >> "$RUN/mosquitto.conf"
    ;;
  mixed|enforced)
    if [ ! -s "$AUTH/passwd" ]; then
      echo "ERROR: MQTT_AUTH_MODE=$MODE pero $AUTH/passwd no existe o está vacío." >&2
      echo "       Crea los usuarios con deploy/mosquitto/mqtt-users.sh antes de activar este modo." >&2
      exit 1
    fi
    if [ "$MODE" = mixed ]; then
      echo "allow_anonymous true" >> "$RUN/mosquitto.conf"
      cat "$CFG/acl.anonymous" "$CFG/acl.users" > "$RUN/acl"
    else
      echo "allow_anonymous false" >> "$RUN/mosquitto.conf"
      cp "$CFG/acl.users" "$RUN/acl"
    fi
    # Mosquitto exige que ambos ficheros sean del usuario que lo ejecuta. El passwd se lee EN
    # SITIO (no una copia) para que un SIGHUP recoja usuarios nuevos sin cortar a nadie; la ACL
    # es una copia generada, así que cambiarla exige reiniciar el contenedor.
    {
      echo "password_file $AUTH/passwd"
      echo "acl_file $RUN/acl"
    } >> "$RUN/mosquitto.conf"
    chown mosquitto:mosquitto "$AUTH/passwd" "$RUN/acl"
    chmod 0600 "$AUTH/passwd" "$RUN/acl"
    ;;
  *)
    echo "ERROR: MQTT_AUTH_MODE='$MODE' no es válido (open | mixed | enforced)." >&2
    exit 1
    ;;
esac

echo "Mosquitto arrancando en modo '$MODE'"
chown -R mosquitto:mosquitto /mosquitto/data 2>/dev/null || true
exec /usr/sbin/mosquitto -c "$RUN/mosquitto.conf"
