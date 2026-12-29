# Multi-stage Dockerfile for PriNova (zero Maven/Gradle needed)
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY src ./src
RUN mkdir -p out && javac -d out src/OllamaService.java src/PriNovaServer.java

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/out ./out
COPY public ./public

# Render automatically sets PORT; default is 8080
ENV HOST=0.0.0.0
ENV PORT=8080
EXPOSE 8080

CMD ["java", "-cp", "out", "PriNovaServer"]
