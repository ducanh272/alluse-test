# Implementation Plan: Kafka Outbox Demo (Order → Inventory)

A learning project. Two Spring Boot services share data through Kafka. The design does not lose events and handles duplicate events correctly:

- **Order Service (producer).** It saves an order and an outbox event in **one DB transaction**. A scheduled relay then publishes the outbox events to Kafka.
- **Inventory Service (consumer).** It consumes the events and, in **one DB transaction**, records the event ID (inbox) and reserves stock. Duplicate events are skipped.

The goal is the simplest design that is still correct. No Debezium, no sagas, no schema registry.

---

## 1. Architecture

```
          POST /orders
               │
┌──────────────▼───────────────┐            ┌───────────────────────────────┐
│ order-service (:8081)        │            │ inventory-service (:8082)     │
│                              │            │                               │
│ tx: INSERT orders            │            │ @KafkaListener                │
│     INSERT outbox            │            │ tx: INSERT processed_events   │
│                              │            │     (skip if duplicate)       │
│ @Scheduled OutboxRelay ──────┼─► Kafka ───┼─►   UPDATE inventory          │
│   poll → send → mark sent    │  topic:    │     INSERT reservation        │
└──────────────┬───────────────┘ order-events└──────────────┬────────────────┘
               │                     │                      │
          Postgres: orders      order-events.DLT     Postgres: inventory
```

### Key decisions

| Decision | Choice | Why |
|---|---|---|
| Project layout | Repo root (`alluse-test/`), Maven parent POM, 2 modules | One build command. The services stay independent and share no code. The old Price test project has been removed (it is still in git history). |
| Language/runtime | Java 17, **Spring Boot 4.2.0** (pinned) | Java 17 is already installed, and it is Boot 4's minimum. Boot 4 brings Jackson 3 and Testcontainers 2 (see risk #1). |
| DB | One Postgres container, two databases (`orders`, `inventory`) | Each service owns its data, and there is still only one container to run |
| Migrations | Flyway; Hibernate `ddl-auto=validate` | The schema is explicit and versioned |
| Kafka message value | JSON **string** (`StringSerializer`/`StringDeserializer`) | Avoids the type-header coupling of `JsonDeserializer` and is easy to inspect |
| Kafka key | `orderId` | Keeps all events for one order in the same partition, in order |
| Producer delivery | Outbox + polling relay (at-least-once) | Atomic with the DB write and needs no extra infrastructure |
| Consumer idempotency | `processed_events` table + unique constraint | Duplicates have no effect |
| Error handling | `DefaultErrorHandler`: 3 retries, then `order-events.DLT` | Simple, and blocking retries keep events in order |
| Tests | JUnit 5 + Mockito (unit), Testcontainers Postgres/Kafka (integration) | Tests run against the real Postgres and Kafka, not mocks |

### Event contract (`order-events` topic, key = `orderId`)

```json
{
  "eventId": "8c1f…-uuid",
  "eventType": "OrderCreated",
  "schemaVersion": 1,
  "occurredAt": "2026-12-16T10:15:30Z",
  "orderId": "3a7e…-uuid",
  "productId": "11111111-1111-1111-1111-111111111111",
  "quantity": 2
}
```

Each service defines its own Java record for this JSON. They share no library on purpose.

### Simplified domain

An order has **one product and one quantity**, with no line items. Inventory has a few seeded products.

---

## 2. Target file layout

```
alluse-test/                         (repo root)
├── pom.xml                          (parent, packaging=pom)
├── docker-compose.yml
├── docker/postgres-init.sql
├── README.md
├── order-service/
│   ├── pom.xml
│   └── src/
│       ├── main/java/com/example/order/
│       │   ├── OrderServiceApplication.java
│       │   ├── api/OrderController.java, CreateOrderRequest.java, OrderResponse.java
│       │   ├── domain/Order.java, OrderStatus.java, OrderRepository.java, OrderService.java
│       │   ├── outbox/OutboxEvent.java, OutboxRepository.java, OutboxRelay.java
│       │   ├── event/OrderCreatedEvent.java
│       │   └── config/KafkaTopicConfig.java
│       ├── main/resources/application.yml
│       ├── main/resources/db/migration/V1__create_orders_and_outbox.sql
│       └── test/java/com/example/order/...
└── inventory-service/
    ├── pom.xml
    └── src/
        ├── main/java/com/example/inventory/
        │   ├── InventoryServiceApplication.java
        │   ├── domain/Inventory.java, InventoryRepository.java,
        │   │          Reservation.java, ReservationStatus.java, ReservationRepository.java,
        │   │          ProcessedEventRepository.java, InventoryService.java
        │   ├── event/OrderCreatedEvent.java
        │   ├── messaging/OrderEventsListener.java
        │   └── config/KafkaConsumerConfig.java
        ├── main/resources/application.yml
        ├── main/resources/db/migration/V1__create_inventory_tables.sql
        ├── main/resources/db/migration/V2__seed_inventory.sql
        └── test/java/com/example/inventory/...
```

---

## 3. Core tasks

Do the tasks in order. Each one ends with a build that compiles and passes its tests. Tasks 2–3 (producer) and Task 4 (consumer DB logic) do not depend on each other, so they can be done in either order.

---

### Task 1: Project skeleton and local infrastructure

**Objective:** Create two Spring Boot apps that start and connect to Postgres and Kafka running in Docker. No business logic yet.

**Scope**
- Parent `pom.xml` (packaging `pom`) with modules `order-service` and `inventory-service`, using `spring-boot-starter-parent` **4.2.0** with Java 17.
- Dependencies for each module:
  - main: `spring-boot-starter-webmvc` (both services: without a web server, inventory-service would exit straight after startup in Task 1, before it has a Kafka listener), `spring-boot-starter-data-jpa`, `spring-boot-starter-kafka`, `spring-boot-starter-flyway`, `flyway-database-postgresql`, `postgresql`
  - test: `spring-boot-starter-test`, `spring-kafka-test`, `spring-boot-testcontainers`, Testcontainers 2 modules `testcontainers-postgresql`, `testcontainers-kafka`, `testcontainers-junit-jupiter`. Add Boot 4's per-technology test starters (for example `spring-boot-starter-webmvc-test`) where a test slice or `@AutoConfigureMockMvc` needs them.
  - In Boot 4, auto-configuration is split by technology. A missing starter usually shows up as a bean that is never created, not as a compile error. Confirm each artifact name against the Boot 4.2.0 dependency list before writing code.
- Add the Maven wrapper (`mvnw`) at the root.
- `docker-compose.yml`:
  - `postgres:17-alpine` on port 5432 (user `app` / password `app`), which runs `docker/postgres-init.sql` to create `orders` and `inventory`
  - `apache/kafka` (KRaft, single node) on port 9092, with a healthcheck for each service
- `application.yml` for each service: server port (8081 for order, 8082 for inventory), datasource, `spring.jpa.hibernate.ddl-auto=validate`, `spring.kafka.bootstrap-servers=localhost:9092`.
- An empty Flyway migration folder in each service. Flyway has to tolerate having no migrations yet (Spring Boot property `spring.flyway.fail-on-missing-locations=false`, or a placeholder `V0`).

**Files to create**
`pom.xml`, `mvnw`, `.mvn/`, `docker-compose.yml`, `docker/postgres-init.sql`, `.gitignore`, both module `pom.xml` files, both `*Application.java`, both `application.yml`, both `*ApplicationTests.java`, both `TestcontainersConfiguration.java` (shared test setup that later integration tests reuse)

**Acceptance criteria**
- `docker compose up -d` starts both containers, and they become healthy.
- Both apps start with `spring-boot:run` without errors.
- `./mvnw verify` passes from the root.

**Tests**
- `OrderServiceApplicationTests.contextLoads()` and `InventoryServiceApplicationTests.contextLoads()`, both using Testcontainers (`@ServiceConnection` Postgres + Kafka), so the tests don't depend on docker-compose.

**Verification**
```bash
docker compose up -d && docker compose ps            # both healthy
docker compose exec postgres psql -U app -l          # lists orders, inventory
./mvnw verify
./mvnw -pl order-service spring-boot:run             # starts on :8081
./mvnw -pl inventory-service spring-boot:run         # starts on :8082
```

---

### Task 2: Order Service creates the order and outbox row in one transaction

**Objective:** `POST /orders` saves the order **and** its `OrderCreated` outbox row atomically. Nothing touches Kafka yet.

**Scope**
- Flyway `V1__create_orders_and_outbox.sql`:
  - `orders(id UUID PK, product_id UUID, quantity INT CHECK > 0, status VARCHAR, version BIGINT, created_at, updated_at)`
  - `outbox(id BIGSERIAL PK, event_id UUID UNIQUE, aggregate_type, aggregate_id, event_type, topic, payload JSONB, created_at, published_at NULL, attempts INT DEFAULT 0, last_error TEXT)`
  - Partial index on `outbox(id) WHERE published_at IS NULL`.
- JPA entities `Order` and `OutboxEvent`, and repositories for both.
- `OrderCreatedEvent` record, serialized with Jackson 3's `JsonMapper` (package `tools.jackson.databind`, injected by Boot).
- `OrderService.createOrder(productId, quantity)`, marked `@Transactional`, which takes plain values so the domain doesn't depend on the API classes:
  1. saves `Order` with status `CREATED`
  2. builds `OrderCreatedEvent` with a new `eventId`
  3. saves `OutboxEvent` with `topic=order-events`, `aggregate_id=orderId` and the JSON payload
- `OrderController`:
  - `POST /orders` with `{productId, quantity}` returns `201` and `OrderResponse`
  - `GET /orders/{id}` returns `200` or `404`
  - Bean validation: `quantity >= 1`, `productId` not null; invalid input returns `400`.

**Files**
- Create: `V1__create_orders_and_outbox.sql`, `domain/*`, `outbox/OutboxEvent.java`, `outbox/OutboxRepository.java`, `event/OrderCreatedEvent.java`, `api/*`
- Modify: `order-service/pom.xml` (add `spring-boot-starter-validation`, and `spring-boot-starter-webmvc-test` for `@AutoConfigureMockMvc`), root `pom.xml` (add `maven-failsafe-plugin` so `*IT` tests run during `verify`)

**Acceptance criteria**
- One `POST` creates exactly one `orders` row and one `outbox` row (with `published_at IS NULL`) whose payload contains the order's ID.
- If the outbox insert fails, the order row is rolled back too.
- Invalid requests return `400` and write nothing.

**Tests**
- Unit test `OrderServiceTest` (Mockito): the outbox event has the correct type, topic, aggregate ID and payload fields, and a non-null `eventId`.
- Integration test `CreateOrderIT` (Testcontainers Postgres, `@SpringBootTest` + `MockMvc`):
  - `POST` gives one order and one unpublished outbox row
  - `GET` returns the saved order
  - invalid body returns `400` and both tables stay empty
- Integration test `OrderAtomicityIT`: replace `OutboxRepository` with a `@MockitoBean` whose `save` flushes the pending `orders` INSERT to the database and then throws. Assert that `orders` is empty afterwards. The flush matters: without it Hibernate would never send the INSERT, and the test would pass even without a transaction.

**Verification**
```bash
./mvnw -pl order-service verify
curl -i -X POST localhost:8081/orders -H 'Content-Type: application/json' \
  -d '{"productId":"11111111-1111-1111-1111-111111111111","quantity":2}'
docker compose exec postgres psql -U app -d orders \
  -c "select id, event_type, aggregate_id, published_at from outbox;"
```

---

### Task 3: Order Service outbox relay (publish to Kafka)

**Objective:** A scheduled relay publishes the unpublished outbox rows to Kafka, in order, and marks them as published.

**Scope**
- `@EnableScheduling`. `KafkaTopicConfig` declares the `NewTopic` beans `order-events` (3 partitions, replication factor 1) and `order-events.DLT` (3 partitions, so it matches the default DLT partition mapping).
- Producer settings in `application.yml`: `acks=all`, `enable.idempotence=true`, String key and value serializers, and short timeouts so a down broker fails fast (`delivery.timeout.ms≈10000`, `request.timeout.ms≈5000`, `max.block.ms≈5000`).
- `OutboxRepository.findUnpublishedBatch(limit)`: a native query `… WHERE published_at IS NULL ORDER BY id LIMIT :limit FOR UPDATE SKIP LOCKED`.
- `OutboxRelay.publishPending()`, which runs with `@Scheduled(fixedDelay = 1000)` and `@Transactional`:
  - for each row in order: `kafkaTemplate.send(topic, aggregateId, payload).get(timeout)`, then set `published_at = now()`
  - on an exception: increment `attempts`, set `last_error`, and **stop the batch**, so later events for the same order are not published ahead of the failed one
- Logging: one INFO line per published event (eventId, partition, offset), and a WARN line on failure.

**Files**
- Create: `outbox/OutboxRelay.java`, `config/KafkaTopicConfig.java`
- Modify: `OutboxRepository.java`, `OrderServiceApplication.java` (`@EnableScheduling`), `application.yml`

**Acceptance criteria**
- Within about 2 seconds of `POST /orders`, a message appears on `order-events` with key = `orderId` and the expected JSON value, and its outbox row has `published_at` set.
- With Kafka stopped, orders are still accepted, and their rows stay unpublished with `attempts > 0`. When Kafka is back, they are published in their original order.
- A row is never marked published unless the send succeeded.

**Tests**
- Unit test `OutboxRelayTest` (mocked `KafkaTemplate` and repository):
  - success marks the row published
  - a failed send increments `attempts`, sets `last_error`, and leaves the remaining rows untouched
- Integration test `OutboxRelayIT` (Testcontainers Postgres + Kafka): create an order, then consume from `order-events` with a test consumer and check the key, the value, and that `published_at` is set. Use Awaitility for the asynchronous check (it is included with `spring-boot-starter-test`).

**Verification**
```bash
./mvnw -pl order-service verify
./mvnw -pl order-service spring-boot:run
curl -X POST localhost:8081/orders -H 'Content-Type: application/json' \
  -d '{"productId":"11111111-1111-1111-1111-111111111111","quantity":2}'
docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic order-events --from-beginning \
  --property print.key=true
# Failure drill
docker compose stop kafka   # POST a few orders; check that attempts increases
docker compose start kafka  # rows get published
```

---

### Task 4: Inventory Service schema and idempotent reservation logic

**Objective:** `InventoryService.reserve(event)` applies an `OrderCreated` event exactly once in its effect. Kafka is not involved yet.

**Scope**
- Flyway `V1__create_inventory_tables.sql`:
  - `inventory(product_id UUID PK, available_qty INT CHECK >= 0, reserved_qty INT CHECK >= 0, version BIGINT)`
  - `inventory_reservations(id UUID PK, order_id UUID, product_id UUID FK, quantity INT, status VARCHAR, created_at, UNIQUE(order_id, product_id))`
  - `processed_events(consumer_name VARCHAR, event_id UUID, event_type VARCHAR, processed_at TIMESTAMPTZ, PRIMARY KEY(consumer_name, event_id))`
- Flyway `V2__seed_inventory.sql`: 2–3 products with fixed UUIDs, for example `1111…` with quantity 10 and `2222…` with quantity 0.
- `ProcessedEventRepository.markProcessed(consumerName, eventId, type)`: a **`JdbcTemplate`** call to `INSERT … ON CONFLICT DO NOTHING` that returns `true` if a row was inserted. Not JPA `save()`, which would silently merge.
- `InventoryService.reserve(OrderCreatedEvent)`, marked `@Transactional`:
  1. if `markProcessed` returns `false`, log "duplicate, skipped" and return
  2. load the inventory row with a pessimistic lock (`@Lock(PESSIMISTIC_WRITE)`)
  3. if the product is unknown or there isn't enough stock, insert a reservation with status `FAILED`
  4. otherwise subtract from `available_qty`, add to `reserved_qty`, and insert a reservation with status `RESERVED`
- Business failures (unknown product, insufficient stock) are **recorded as data, not thrown**, so they are never retried or sent to the DLT.

**Files**
- Create: both migrations, `domain/*`, `event/OrderCreatedEvent.java`

**Acceptance criteria**
- Enough stock: inventory is decremented and the reservation is `RESERVED`.
- Not enough stock or an unknown product: inventory is unchanged and the reservation is `FAILED`.
- The same `eventId` processed twice has the same result as processing it once.
- If any step throws, everything rolls back, including the `processed_events` row, so a retry can process the event again.

**Tests**
- Integration test `InventoryServiceIT` (Testcontainers Postgres) covering:
  - success
  - insufficient stock
  - unknown product
  - duplicate `eventId` (called twice, one effect)
  - rollback: a spy throws after `markProcessed`, then assert no `processed_events` row exists

These tests use a real DB because the logic is mostly SQL and constraints, so mocking it would prove little.

**Verification**
```bash
./mvnw -pl inventory-service verify
docker compose exec postgres psql -U app -d inventory -c "select * from inventory;"
```

---

### Task 5: Inventory Service Kafka consumer, retries and DLT

**Objective:** Consume `order-events`, call `InventoryService.reserve`, and commit the offset only after the DB transaction commits. Retry transient errors, and send poison messages to the DLT.

**Scope**
- Consumer settings in `application.yml`:
  - `group-id: inventory-service`
  - `auto-offset-reset: earliest`
  - `enable-auto-commit: false`
  - String deserializers
  - `spring.kafka.listener.ack-mode: record`
- `OrderEventsListener`: `@KafkaListener(topics = "order-events")` receives a `ConsumerRecord<String,String>`, parses the JSON with the injected Jackson 3 `JsonMapper`, skips unknown `eventType` values (with a log line), and calls `inventoryService.reserve(event)`. The listener itself is **not** `@Transactional`, so the transaction boundary stays in the service.
- `KafkaConsumerConfig`: a `DefaultErrorHandler` with `FixedBackOff(1000ms, 3)` and a `DeadLetterPublishingRecoverer`, which publishes to `order-events.DLT` using a `KafkaTemplate<String,String>`.
  - Non-retryable exceptions: Jackson 3's `tools.jackson.core.JacksonException` (unchecked, and it replaces `JsonProcessingException`) and `IllegalArgumentException` go to the DLT immediately.
- The listener also needs a producer for the DLT, so add String key and value serializers for it in `application.yml`.

**Files**
- Create: `messaging/OrderEventsListener.java`, `config/KafkaConsumerConfig.java`
- Modify: `application.yml`, `InventoryServiceApplication.java` (if needed)

**Acceptance criteria**
- A valid event creates a reservation within about 2 seconds.
- The same event published twice produces one reservation and one `processed_events` row.
- Malformed JSON goes to `order-events.DLT` without being retried, and later messages are still consumed.
- A transient DB failure is retried 3 times and then goes to the DLT.
- After restarting the consumer, already-processed messages are not processed again, because their offsets were committed.

**Tests**
- Integration test `OrderEventsListenerIT` (Testcontainers Postgres + Kafka, sending with `KafkaTemplate`) covering:
  - valid event creates a reservation
  - duplicate event gives one reservation
  - malformed message lands on the DLT (checked with a test consumer)
  - a valid message sent after a poison message is still processed

**Verification**
```bash
./mvnw -pl inventory-service verify
./mvnw -pl inventory-service spring-boot:run
docker compose exec kafka /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server localhost:9092 --topic order-events \
  --property parse.key=true --property key.separator=:
# then type:  k1:not-json   → appears on the DLT
docker compose exec kafka /opt/kafka/bin/kafka-consumer-groups.sh \
  --bootstrap-server localhost:9092 --describe --group inventory-service   # lag = 0
```

---

### Task 6: End-to-end run and failure drills (README)

**Objective:** Run both services together and document the failure scenarios, so the learning goals can be seen in practice.

**Scope**
- `README.md` covering:
  - prerequisites
  - `docker compose up`
  - starting both services
  - a `curl` walkthrough
  - SQL queries to inspect each table
  - Kafka CLI commands
- Failure drills to document and run by hand:
  1. **Kafka down:** create orders, which are still saved in the outbox; start Kafka and the events are delivered.
  2. **Consumer down:** create orders and see lag grow; start the consumer and it catches up with no duplicates.
  3. **Duplicate delivery:** re-send a captured event with the console producer; the reservation count is unchanged.
  4. **Insufficient stock:** order product `2222…`; the reservation is `FAILED` and nothing goes to the DLT.
  5. **Poison message:** send it, and it goes to the DLT.
- An optional `scripts/e2e.sh` that runs the happy path and asserts on the results with `psql`.

**Files**
- Create: `README.md`, optionally `scripts/e2e.sh`

**Acceptance criteria**
- Someone new can follow the README from a clean clone and complete every drill.
- `./mvnw verify` passes from the root.

**Tests**
- No new automated tests (each service's pieces already have integration tests). Doing the drills by hand is the verification.

**Verification**
```bash
docker compose up -d
./mvnw verify
./scripts/e2e.sh    # if created
```

---

## 4. Optional improvements (after the core is done)

Each is a separate task. Only do them if you want to learn that topic.

| # | Task | Objective | Main files | Acceptance / tests |
|---|---|---|---|---|
| 7 | Outbox cleanup | A scheduled job deletes published rows older than N days | `outbox/OutboxCleanupJob.java`, `OutboxRepository` | IT: old published rows are deleted; unpublished and recent rows are kept |
| 8 | Saga reply events | Inventory sends `InventoryReserved`/`InventoryReservationFailed` through **its own outbox**. The Order Service consumes them, with its own `processed_events`, and sets the order to `CONFIRMED`/`REJECTED` | Inventory: outbox table, entity, relay. Order: listener, inbox table, migration V2 | E2E IT: the order status ends up `CONFIRMED`, or `REJECTED` when stock is insufficient |
| 9 | Debezium CDC relay | Replace `OutboxRelay` with Kafka Connect, Debezium and the Outbox Event Router | `docker-compose.yml`, connector JSON, remove `OutboxRelay` | Same as the Task 3 acceptance criteria, with no polling |
| 10 | Observability | Actuator health, Kafka consumer lag, and a metric for the unpublished outbox count | `application.yml`, a metrics bean | `/actuator/health` UP; the metric is visible |

---

## 5. Integration risks and mitigations

| # | Risk | Where | Mitigation |
|---|---|---|---|
| 1 | **Boot 4.2.0 differences from Boot 3.** Most tutorials and answers online are for Boot 3. Boot 4 uses Jackson 3 (`tools.jackson.*` packages, unchecked exceptions) and per-technology starters (`spring-boot-starter-kafka`, `-flyway`, `-webmvc`), with test support split into modules. It also uses Testcontainers 2 (renamed artifacts, `org.testcontainers.kafka.KafkaContainer`), and `@MockitoSpyBean` replaces `@SpyBean`. | All tasks | The version is pinned to 4.2.0. Task 1's contextLoads tests check that the dependencies are wired correctly. Don't copy Boot 3 snippets without checking them against the 4.2 docs. |
| 2 | **Flyway with Postgres** needs the separate `flyway-database-postgresql` module, or startup fails with "Unsupported database". | Task 1 | Add it explicitly. The contextLoads test will catch it. |
| 3 | **Hibernate fights Flyway** if `ddl-auto` is `update` or `create`. | Tasks 1–4 | Always use `validate`. Entity/column mismatches then fail fast. |
| 4 | **Ports 5432 or 9092 already in use** by a local Postgres or Kafka. | Task 1 | Check with `lsof -i :5432`. If needed, map the container to 5433 and update `application.yml`. |
| 5 | **Testcontainers can't reach Docker** (Colima or a non-default socket on macOS). | All tests | Check that `docker ps` works first. Set `DOCKER_HOST`/`TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE` if needed. |
| 6 | **Kafka advertised listener.** Apps on the host use `localhost:9092`, which works. Apps moved into containers need a second internal listener. | Task 1 / later | Keep the apps on the host for this project, and note this in the README. |
| 7 | **`@Transactional` self-invocation.** Calling a transactional method from inside the same class skips the transaction proxy, so there is no transaction. | Tasks 2–5 | The transaction boundary is always a public method on a separate bean (`OrderService`, `OutboxRelay`, `InventoryService`), called from another bean. |
| 8 | **The relay holds row locks while Kafka is slow.** The send happens inside the DB transaction. | Task 3 | Short producer timeouts and a small batch size (e.g. 50). Fine for a demo; Debezium (Task 9) removes the problem. |
| 9 | **Duplicates from the relay.** The send succeeded but the commit failed, so the row is published again. | Tasks 3/5 | Expected by design. The consumer's `processed_events` makes it harmless. Drill 3 checks this. |
| 10 | **JPA `save()` on the inbox merges instead of failing**, so duplicates are not detected. | Task 4 | Use `JdbcTemplate` with `INSERT … ON CONFLICT DO NOTHING` and check the affected row count. |
| 11 | **A partly committed DB transaction before a retry.** If the transaction is not one unit, a retry finds `processed_events` already written and skips work that never finished. | Tasks 4–5 | The inbox insert and the business changes happen in one `@Transactional` method. The Task 4 rollback test covers this. |
| 12 | **Retrying business failures** (insufficient stock) blocks the partition and floods the DLT. | Task 5 | Business outcomes are written as `FAILED` reservations, never thrown. Only technical errors are retried. |
| 13 | **Poison message blocks the partition forever.** | Task 5 | Mark parse errors non-retryable and use a bounded `FixedBackOff`, so the message goes to the DLT and consumption moves on. |
| 14 | **Slow processing exceeds `max.poll.interval.ms`**, causing a rebalance loop. | Task 5 | Processing is short and per record. Keep the default `max.poll.records`, or lower it if you see rebalances in the logs. |
| 15 | **Event schema drift.** The two services each define their own event record. | Tasks 2/4 | The JSON contract is defined in §1 and includes `schemaVersion`. Configure the consumer to ignore unknown JSON fields (`FAIL_ON_UNKNOWN_PROPERTIES=false`, which is Spring Boot's default). |

---

## 6. Definition of done (core)

- Tasks 1–6 are complete, and `./mvnw verify` passes from the root.
- An order created through the API leads to a reservation in the Inventory DB.
- The five failure drills in the README behave as documented.
