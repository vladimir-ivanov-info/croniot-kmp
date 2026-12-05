# Mosquitto: autenticación y ACL por fases

Decisión y alternativas rechazadas: `documentation/decisions/0015-mosquitto-autenticacion-acl.md`.

## Quién usa qué

| Cliente | Usuario | Contraseña | Puede |
|---|---|---|---|
| Servidor Ktor | `croniot-server` | `CRONIOT_MQTT_PASSWORD` (`.env` del VPS) | leer `/+/sensor_data` y `/iot_to_server/#`; publicar en `/server/#`, `/server_to_app/#`, `/server_to_devices/#`, `/+/newTasks` |
| App Android | `croniot-app` | `CRONIOT_MQTT_APP_PASSWORD` (entorno o `local.properties` al compilar) | solo leer `/server_to_app/#`, `/server_to_devices/#`, `/server/feature_flags/+`, `/+/newTasks` |
| Dispositivo | su `uuid` | su `device_token` (el que ya guarda tras registrarse) | publicar `/<uuid>/sensor_data` e `/iot_to_server/+/<uuid>`; leer `/server/<uuid>/#` |

Las reglas están en `acl.users`. Sin regla que case, se deniega.

## Los tres modos (`MQTT_AUTH_MODE` en `/opt/croniot/.env`)

| Modo | Anónimo | Autenticado | Para qué |
|---|---|---|---|
| `open` (por defecto) | entra, acceso total | entra con cualquier contraseña, sin ACL | Igual que antes de esta PR. No cambia nada al desplegar |
| `mixed` | entra, acceso total (firmware viejo) | contraseña correcta + ACL | Transición: servidor y app ya con usuario, placas viejas aún anónimas |
| `enforced` | rechazado | contraseña correcta + ACL | Estado final |

`entrypoint.sh` monta `mosquitto.conf` + el modo, y **se niega a arrancar** en `mixed`/`enforced`
si `auth/passwd` está vacío (para no dejar a todos fuera sin aviso).

## Plan de despliegue (sin cortar a los dispositivos ya desplegados)

1. **Desplegar la PR en `open`.** No cambia el comportamiento. El servidor y la app nuevos ya
   saben enviar usuario/contraseña, que `open` ignora.
2. **Crear usuarios** en el VPS (`cd /opt/croniot`):
   ```bash
   mosquitto/mqtt-users.sh add croniot-server   # imprime la contraseña una sola vez
   mosquitto/mqtt-users.sh add croniot-app
   mosquitto/mqtt-users.sh sync-devices          # un usuario por dispositivo registrado
   ```
   (el broker tiene que estar arrancado con el `docker-compose.yml`; si aún no existe `auth/`
   se crea). Poner la contraseña del servidor en `.env` (`CRONIOT_MQTT_PASSWORD`), la de la app en
   `CRONIOT_MQTT_APP_PASSWORD` al compilar el APK, y recrear el servidor.
3. **Actualizar el firmware** de los dispositivos para que envíen usuario/contraseña (pendiente en
   `croniot-iot`, ver `documentation/PENDIENTES.md`). Hasta entonces siguen entrando anónimos.
4. **Pasar a `mixed`** (`MQTT_AUTH_MODE=mixed`, `docker compose up -d mosquitto`). Reinicia el
   broker: las placas reconectan solas. Comprobar que servidor y app siguen funcionando.
   Mientras haya placas anónimas, **no hay protección real**: quien no manda usuario sigue
   teniendo acceso total.
5. **Cuando todas las placas lleven el firmware nuevo** (comprobarlo con la lista de clientes
   anónimos, abajo), **pasar a `enforced`**.

Volver atrás en cualquier momento: poner `MQTT_AUTH_MODE=open` y `docker compose up -d mosquitto`.

Ver quién conecta sin usuario antes de `enforced`: en `mixed`, `docker compose logs mosquitto`
muestra cada `New client connected ... as <id> (... u'<usuario>')`; los `u'<anónimo>'`/sin usuario
son las placas pendientes.

## Credenciales de los dispositivos

Usuario = `uuid`, contraseña = `device_token` (Postgres, tabla `device_token`). El dispositivo ya
tiene ambos en su NVS tras `/api/register_client`. `mqtt-users.sh sync-devices` copia los de la BD
al fichero de contraseñas (hasheados). Hay que **ejecutarlo tras registrar un dispositivo nuevo**
(hoy no es automático: ver "Pendiente" en el ADR) y `reload` para que Mosquitto lo lea sin cortar
conexiones.

- **Rotar** una contraseña: cambiar el token en la BD (o `MQTT_PASSWORD=... mqtt-users.sh add <uuid>`)
  y `reload`; el dispositivo tiene que recibir la nueva (hoy solo por reflasheo/re-registro).
- **Revocar** un dispositivo robado: `mqtt-users.sh remove <uuid>` + `reload`. Mosquitto no corta las
  sesiones abiertas; para echarlo ya: `docker compose restart mosquitto`.
- `croniot-server` y `croniot-app` son nombres reservados; el script rechaza dispositivos `croniot-*`
  y nombres con caracteres distintos de `[A-Za-z0-9._-]` (evita comodines en `%u` de la ACL).

## Probar en local

```bash
deploy/mosquitto/test-acl.sh
```
Levanta Mosquitto en Docker en los tres modos y comprueba con `mosquitto_pub`/`mosquitto_sub` qué
puede y qué no puede hacer cada tipo de cliente.

## Límites conocidos

- **El tráfico va en claro** (1883, sin TLS): quien escuche la red ve las contraseñas MQTT. Esto
  cierra la suplantación y la lectura *cruzada* entre dispositivos, no la escucha en tránsito.
- **La app comparte usuario**: la contraseña va dentro del APK. Por eso es de solo lectura, pero
  cualquiera que extraiga el APK puede leer los temas de todos los dispositivos.
- `auth/passwd` queda con propietario uid 1883 y modo 0600: leerlo en el host exige `sudo`.
