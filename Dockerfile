FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /workspace
COPY pom.xml ./
COPY src ./src
COPY examples ./examples
ARG MAVEN_MIRROR_URL
RUN --mount=type=cache,target=/root/.m2 \
    if [ -n "$MAVEN_MIRROR_URL" ]; then \
        printf '<settings><mirrors><mirror><id>build-mirror</id><mirrorOf>*</mirrorOf><url>%s</url></mirror></mirrors></settings>' "$MAVEN_MIRROR_URL" > /tmp/maven-settings.xml; \
        mvn -s /tmp/maven-settings.xml -B -ntp -DskipTests package; \
    else \
        mvn -B -ntp -DskipTests package; \
    fi

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /workspace/target/bank-reconciliation-0.1.0-SNAPSHOT.jar app.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
