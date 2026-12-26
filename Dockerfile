# One stage builds everything, then there is one small image per program. It uses nothing that needs BuildKit.
FROM eclipse-temurin:25-jdk AS build
# ./demo down --images finds unnamed leftovers of our builds by this label.
LABEL dev.owenlee.edisaga.stage=build
WORKDIR /src
# First only the POMs: this layer downloads the libraries and is used again until a POM changes.
COPY mvnw pom.xml ./
COPY .mvn .mvn
COPY contracts/pom.xml contracts/
COPY messaging/pom.xml messaging/
COPY edi/pom.xml edi/
COPY carrier-sim/pom.xml carrier-sim/
COPY edi-gateway/pom.xml edi-gateway/
COPY order/pom.xml order/
COPY inventory/pom.xml inventory/
COPY shipment/pom.xml shipment/
COPY demo-tools/pom.xml demo-tools/
RUN ./mvnw -q -B -DskipTests -Dspring-boot.repackage.skip=true package
COPY . .
RUN ./mvnw -q -B -DskipTests package

FROM eclipse-temurin:25-jre AS program
LABEL dev.owenlee.edisaga.stage=program
WORKDIR /app

# The services use half of their memory for the heap; the rest is for threads, classes and network buffers.
# A service that runs out of memory stops at once and is started again, instead of living on half broken.
FROM program AS edi-gateway
COPY --from=build /src/edi-gateway/target/edi-gateway-*.jar app.jar
# Less heap than the others: with large files the gateway needs much memory next to it, for network buffers and the like.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=40", "-XX:+UseSerialGC", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]

FROM program AS order
COPY --from=build /src/order/target/order-*.jar app.jar
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-XX:+UseSerialGC", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]

FROM program AS inventory
COPY --from=build /src/inventory/target/inventory-*.jar app.jar
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-XX:+UseSerialGC", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]

FROM program AS shipment
COPY --from=build /src/shipment/target/shipment-*.jar app.jar
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-XX:+UseSerialGC", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]

FROM program AS carrier-sim
COPY --from=build /src/carrier-sim/target/lib lib
COPY --from=build /src/carrier-sim/target/carrier-sim-*.jar app.jar
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-XX:+UseSerialGC", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar", \
  "/journal/bookings"]

FROM program AS tools
COPY --from=build /src/demo-tools/target/lib lib
COPY --from=build /src/demo-tools/target/demo-tools-*.jar app.jar
ENTRYPOINT ["java", "-Dslf4j.internal.verbosity=ERROR", "-jar", "app.jar"]
