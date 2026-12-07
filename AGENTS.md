# CommerceHub backend

- Common Ground API for the synthetic catalog, merchant offer versions, quotes and simulated customer orders.
- Spring Boot 3.5, Maven, and a Java 17 build target. Flyway owns the schema for H2 and PostgreSQL.
- The API binds to loopback port 5302. The frontend uses 5301; isolated Playwright uses 5303 and 5304.
- Start with `mvn spring-boot:run`. Verify with `mvn -B -Dspring.profiles.active=test -Pquality verify`.
- Money uses integer minor units. The API owns pricing, stock, order state and authorization.
- The frontend content model is `../commercehub-frontend/public/commercehub-model.json`.
- The local event pipeline uses an outbox and optional local Kafka. External stock holds use a test fixture.
- See [README](README.md), [architecture](docs/architecture.md) and [OpenAPI](docs/openapi.yaml).
