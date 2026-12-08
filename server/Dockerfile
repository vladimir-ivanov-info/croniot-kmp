# Imagen de producción del servidor. El JAR lo compila el CI (./gradlew :server:shadowJar)
# y se copia aquí: la imagen no compila nada.
# Secretos (.env) y keystore (.p12) NO van en la imagen: se inyectan en el VPS (deploy/).
FROM amazoncorretto:21-alpine

WORKDIR /app

COPY build/libs/server-1.0.0-all.jar /app/server.jar

# 8090 HTTP, 8443 HTTPS (el keystore se monta en /app/croniot-keystore.p12)
EXPOSE 8090 8443

# No hay admin-ui dentro del contenedor: se evita el warning de AdminUiLauncher
ENV CRONIOT_ADMIN_UI=false

# En producción el compose se gestiona desde fuera: no hay `docker` dentro del contenedor
ENV CRONIOT_MANAGE_DOCKER=false

# Opciones de la JVM por entorno (perfiles de deploy/: vacío = valores por defecto de la JVM,
# que es lo que había antes). `exec` para que la JVM sea el PID 1 y reciba el SIGTERM de Docker.
ENV JAVA_OPTS=""
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/server.jar"]
