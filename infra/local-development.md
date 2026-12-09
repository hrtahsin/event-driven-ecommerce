# Local development and verification

Run the following commands from the repository root. Use JDK 21, Maven, and Docker with the Compose plugin. Python 3 runs the same integration report check as CI.

## Verify the build

```bash
java -version
mvn -version
docker version
docker compose version
```

Check that Maven reports Java 21 even if another JDK is installed. On macOS, you can select it with `export JAVA_HOME=$(/usr/libexec/java_home -v 21)`.

The verification baseline passed with Java 21.0.2, Maven 3.10.0, and Docker Engine 29.6.2.

```bash
# Unit tests
mvn -B clean test

# Full verification with Docker running
mvn -B clean verify
python3 scripts/check-integration-reports.py
```

The unit phase uses Surefire and runs without Docker. Maven `verify` runs `*IntegrationTest` suites through Failsafe. Testcontainers starts its own disposable PostgreSQL instances using `postgres:16-alpine`. CI requires a report from the Identity, Catalog, Order, and Inventory integration suites, checks for skips, and uploads the XML reports.

The build pins Testcontainers 1.21.4 for compatibility with recent Docker engines. If a Docker 29 host still rejects the client's API version, try `mvn -B -Dapi.version=1.44 clean verify` as a command-local workaround. [Testcontainers 1.21.4 release](https://github.com/testcontainers/testcontainers-java/releases/tag/1.21.4)

## Start the local stack

```bash
./scripts/dev-up.sh
mvn -B clean package
```

Compose starts PostgreSQL 16 on `localhost:55432`, Kafka 3.9.2 on `localhost:29092`, and Kafka UI on `http://localhost:8088`. The Maven command packages the entire reactor in one build so each application can use the shared library.

Launch each service in its own terminal. Start Gateway after the services you want to call are ready.

```bash
java -jar services/identity-service/target/identity-service-0.1.0-SNAPSHOT.jar
java -jar services/catalog-service/target/catalog-service-0.1.0-SNAPSHOT.jar
java -jar services/order-service/target/order-service-0.1.0-SNAPSHOT.jar
java -jar services/inventory-service/target/inventory-service-0.1.0-SNAPSHOT.jar
java -jar services/payment-service/target/payment-service-0.1.0-SNAPSHOT.jar
java -jar services/notification-service/target/notification-service-0.1.0-SNAPSHOT.jar
java -jar services/gateway/target/gateway-0.1.0-SNAPSHOT.jar
```

The service configurations provide local development defaults. Check Gateway at `http://localhost:8080/actuator/health`. The individual services expose the same path on ports `8081` through `8086` in the order shown above.

## Stop or reset

Stop the Java processes with Ctrl+C, then run `./scripts/dev-down.sh`. It stops the Compose containers and preserves their data.

Run `./scripts/dev-reset.sh` when you want a fresh environment. It removes the Compose containers and volumes, including local database and broker data. The next `./scripts/dev-up.sh` initializes the databases again.
