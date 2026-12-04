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

ENTRYPOINT ["java", "-jar", "/app/server.jar"]
