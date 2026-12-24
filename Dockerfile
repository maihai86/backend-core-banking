# syntax=docker/dockerfile:1
# Context = artifact của CI (app.jar đã test), không build lại trong image.
FROM eclipse-temurin:25-jre-alpine AS layers
WORKDIR /work
COPY app.jar .
RUN java -Djarmode=tools -jar app.jar extract --layers --destination out

FROM eclipse-temurin:25-jre-alpine
RUN apk upgrade --no-cache \
 && addgroup -S -g 10001 app && adduser -S -u 10001 -G app app
WORKDIR /app
COPY --from=layers /work/out/dependencies/ ./
COPY --from=layers /work/out/spring-boot-loader/ ./
COPY --from=layers /work/out/snapshot-dependencies/ ./
COPY --from=layers /work/out/application/ ./
USER 10001:10001
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]
