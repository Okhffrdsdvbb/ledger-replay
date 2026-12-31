# Build the executable JAR with Maven before sending this tiny context.
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --chown=10001:10001 target/ledger-replay.jar /app/ledger-replay.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java","-XX:ActiveProcessorCount=2","-XX:+UseSerialGC","-Xms48m","-Xmx192m","-XX:MaxMetaspaceSize=144m","-XX:ReservedCodeCacheSize=64m","-XX:MaxDirectMemorySize=32m","-Xss512k","-jar","/app/ledger-replay.jar"]
