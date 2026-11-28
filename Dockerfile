FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml .
RUN mvn -B dependency:go-offline
COPY src src
RUN mvn -B verify

FROM eclipse-temurin:21-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends fonts-noto-cjk && rm -rf /var/lib/apt/lists/* \
    && groupadd --system visual && useradd --system --gid visual --home-dir /app visual
WORKDIR /app
COPY --from=build /workspace/target/product-visual-generator-1.0.0.jar app.jar
RUN mkdir -p /app/var /app/outputs && chown -R visual:visual /app
USER visual
ENV SERVER_ADDRESS=0.0.0.0
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=65", "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-jar", "app.jar"]
