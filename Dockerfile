# Stage 1: Install shared aiops-context-starter & build geo-time-mcp-server
FROM maven:3.9.9-eclipse-temurin-21-alpine AS builder
WORKDIR /build

# 1. Build and install aiops-context-starter into container's ~/.m2
COPY aiops-context-starter/pom.xml aiops-context-starter/pom.xml
COPY aiops-context-starter/src aiops-context-starter/src
RUN mvn -f aiops-context-starter/pom.xml clean install -DskipTests -B

# 2. Build geo-time-mcp-server
COPY geo-time-mcp-server/pom.xml geo-time-mcp-server/pom.xml
COPY geo-time-mcp-server/src geo-time-mcp-server/src
RUN mvn -f geo-time-mcp-server/pom.xml clean package -DskipTests -B

# Stage 2: Runtime image
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=builder /build/geo-time-mcp-server/target/*.jar app.jar
EXPOSE 8083
ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar app.jar"]
