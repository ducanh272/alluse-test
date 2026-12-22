# Kafka Outbox Demo: Order → Inventory

A small learning project: two Spring Boot services that share events through Kafka **without losing events and without applying any event twice**.

- **order-service** (port 8081) saves an order and an `OrderCreated` event in **one database transaction** (the *transactional outbox*). A scheduled relay then publishes the saved events to Kafka.
- **inventory-service** (port 8082) consumes the events and, in **one database transaction**, records the event ID (the *inbox*) and reserves stock. An event it has already seen is skipped.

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

## Contents

1. [How it works](#how-it-works)
2. [Prerequisites](#prerequisites)
3. [Start the infrastructure](#start-the-infrastructure)
4. [Start the services](#start-the-services)
5. [Walkthrough: place an order](#walkthrough-place-an-order)
6. [Inspecting the databases](#inspecting-the-databases)
7. [Kafka commands](#kafka-commands)
8. [Failure drills](#failure-drills)
9. [Automated checks](#automated-checks)
10. [Resetting everything](#resetting-everything)
11. [Troubleshooting](#troubleshooting)

---

## How it works

### Producer side: the outbox (order-service)

`POST /orders` runs `OrderService.createOrder`, one `@Transactional` method that inserts:

- a row in `orders`
- a row in `outbox`, holding the event JSON, with `published_at = NULL`

Both rows are committed, or neither is. Nothing talks to Kafka during the request, so an order is accepted even when Kafka is down.

Every second, `OutboxRelay.publishPending` locks the oldest unpublished rows (`FOR UPDATE SKIP LOCKED`). It sends each one to the `order-events` topic, with the order ID as the message key, and sets `published_at` once Kafka confirms the send. If a send fails, the relay records `attempts` and `last_error` on that row and **stops the batch**, so a later event can't overtake the failed one. The row is retried on the next run.

Delivery is **at-least-once**: if the send succeeds but the database commit then fails, the event is sent again. The consumer deals with that.

### Consumer side: the inbox (inventory-service)

`OrderEventsListener` reads `order-events` and calls `InventoryService.reserve`, one `@Transactional` method that:

1. inserts the event ID into `processed_events` with `ON CONFLICT DO NOTHING`. If nothing was inserted, the event was already applied, so it returns without doing anything.
2. locks the product's `inventory` row (`SELECT … FOR UPDATE`), so two orders can't both take the last unit.
3. saves a reservation: `RESERVED` (and moves the stock from available to reserved), or `FAILED` with a reason (`UNKNOWN_PRODUCT` or `INSUFFICIENT_STOCK`).

The Kafka offset is committed only after that transaction commits. If the service crashes in between, the event is delivered again and step 1 turns it into a no-op.

### Errors

| What goes wrong | What happens |
|---|---|
| Not enough stock, unknown product | Normal outcome: a `FAILED` reservation is saved. Never retried, never sent to the DLT. |
| Message isn't valid JSON, or the event is invalid (e.g. quantity 0) | Can never succeed: sent to `order-events.DLT` immediately. |
| Anything else (e.g. the database is down) | Retried 3 times, 1 second apart, then sent to `order-events.DLT`. |

Retries happen in place, which holds up the partition, so events for the same order stay in order. After a message goes to the DLT, its offset is committed and consumption moves on.

### Where to look in the code

| Concept | File |
|---|---|
| Order + outbox in one transaction | `order-service/.../domain/OrderService.java` |
| Polling relay | `order-service/.../outbox/OutboxRelay.java` |
| Inbox insert | `inventory-service/.../domain/ProcessedEventRepository.java` |
| Idempotent reservation | `inventory-service/.../domain/InventoryService.java` |
| Kafka listener | `inventory-service/.../messaging/OrderEventsListener.java` |
| Retries and DLT | `inventory-service/.../config/KafkaConsumerConfig.java` |
| Schemas | `*/src/main/resources/db/migration/*.sql` |

### The event

Topic `order-events`, key = order ID, value:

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

Each service has its own Java record for this JSON, and they share no code on purpose. The outbox stores the payload as Postgres `JSONB`, so the message you see on Kafka may have its keys in a different order and extra spaces. It is the same JSON.

### Seeded products

| Product ID | Stock at start | Use it for |
|---|---|---|
| `11111111-1111-1111-1111-111111111111` | 10 | Small stock: runs out after a few orders |
| `22222222-2222-2222-2222-222222222222` | 0 | Always fails with `INSUFFICIENT_STOCK` |
| `33333333-3333-3333-3333-333333333333` | 100 | Most of the walkthrough and drills |

Any other product ID fails with `UNKNOWN_PRODUCT`.

---

## Prerequisites

- **Java 17** or newer (`java -version`). Maven is not needed: the repo includes the Maven wrapper `./mvnw`.
- **Docker** with Docker Compose v2 (`docker compose version`). Docker Desktop, Colima and OrbStack all work.
- **curl**.
- Ports **5432**, **9092**, **8081** and **8082** free on your machine. See [Troubleshooting](#troubleshooting) if they aren't.

The first `./mvnw` run downloads Maven and the dependencies, which takes a few minutes.

---

## Start the infrastructure

```bash
docker compose up -d --wait
docker compose ps
```

`--wait` returns once both containers are healthy. You should see `outbox-postgres` and `outbox-kafka` with status `healthy`.

- **Postgres 17** on `localhost:5432`, user `app`, password `app`. On first start, `docker/postgres-init.sql` creates the databases `orders` and `inventory`. Each service creates its own tables with Flyway when it starts.
- **Kafka 4.4** (single node, KRaft) on `localhost:9092`. Each service creates the `order-events` and `order-events.DLT` topics (3 partitions each) when it starts.

Check the databases:

```bash
docker compose exec postgres psql -U app -l      # lists orders and inventory
```

---

## Start the services

Use two terminals, both in the repo root:

```bash
# Terminal 1
./mvnw -pl order-service spring-boot:run        # http://localhost:8081
```

```bash
# Terminal 2
./mvnw -pl inventory-service spring-boot:run    # http://localhost:8082
```

Each is ready when it logs `Started …Application`. Stop a service with `Ctrl+C`.

The services run on your machine, not in Docker. That matters because Kafka tells its clients to connect to `localhost:9092`, which only works from the host. Running the apps in containers would need a second Kafka listener.

---

## Walkthrough: place an order

**1. Create an order** (in a third terminal):

```bash
curl -i -X POST localhost:8081/orders -H 'Content-Type: application/json' \
  -d '{"productId":"33333333-3333-3333-3333-333333333333","quantity":2}'
```

You get `201 Created`, a `Location` header, and the order:

```json
{"id":"9d41640b-…","productId":"33333333-…","quantity":2,"status":"CREATED","createdAt":"…"}
```

Save the ID to use in the next steps:

```bash
ORDER_ID=<paste the id here>
```

**2. Read it back:**

```bash
curl -s localhost:8081/orders/$ORDER_ID
```

**3. Watch it move through the system.** Within about a second:

- order-service logs `Published outbox event … to order-events-<partition> at offset …`
- inventory-service logs `Order <id>: RESERVED x2 of product 33333333-…`

**4. Check both databases:**

```bash
# The outbox row is now published
docker compose exec postgres psql -U app -d orders \
  -c "select event_id, published_at, attempts from outbox where aggregate_id = '$ORDER_ID';"

# The reservation, and the stock it took
docker compose exec postgres psql -U app -d inventory \
  -c "select status, quantity, failure_reason from inventory_reservations where order_id = '$ORDER_ID';" \
  -c "select * from inventory;"
```

**Invalid requests** return `400 Bad Request` and write nothing:

```bash
curl -i -X POST localhost:8081/orders -H 'Content-Type: application/json' \
  -d '{"productId":"33333333-3333-3333-3333-333333333333","quantity":0}'
```

---

## Inspecting the databases

Open an interactive shell with `docker compose exec postgres psql -U app -d orders` (or `-d inventory`), or run single queries as below.

### orders database

```bash
# Orders
docker compose exec postgres psql -U app -d orders \
  -c "select id, product_id, quantity, status, created_at from orders order by created_at desc limit 10;"

# Outbox: what has been published, and any failures
docker compose exec postgres psql -U app -d orders \
  -c "select id, event_type, aggregate_id, published_at, attempts,
             regexp_replace(last_error, '^.* <- ', '') as last_error
      from outbox order by id desc limit 10;"

# Events still waiting to be published
docker compose exec postgres psql -U app -d orders \
  -c "select count(*) from outbox where published_at is null;"

# The JSON of the latest event
docker compose exec postgres psql -U app -d orders \
  -c "select jsonb_pretty(payload) from outbox order by id desc limit 1;"
```

### inventory database

```bash
# Stock
docker compose exec postgres psql -U app -d inventory -c "select * from inventory;"

# Reservations
docker compose exec postgres psql -U app -d inventory \
  -c "select order_id, product_id, quantity, status, failure_reason, created_at
      from inventory_reservations order by created_at desc limit 10;"

# The inbox: events already applied
docker compose exec postgres psql -U app -d inventory \
  -c "select event_id, event_type, processed_at from processed_events order by processed_at desc limit 10;"

# Reservation totals by outcome
docker compose exec postgres psql -U app -d inventory \
  -c "select status, failure_reason, count(*) from inventory_reservations group by 1, 2;"
```

---

## Kafka commands

The Kafka command-line tools are inside the Kafka container, under `/opt/kafka/bin`.

```bash
# List topics
docker compose exec kafka /opt/kafka/bin/kafka-topics.sh \
  --bootstrap-server localhost:9092 --list

# Partitions of order-events
docker compose exec kafka /opt/kafka/bin/kafka-topics.sh \
  --bootstrap-server localhost:9092 --describe --topic order-events

# Read every event, showing key and value (Ctrl+C to stop)
docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic order-events --from-beginning \
  --formatter-property print.key=true --formatter-property key.separator='|'

# Read the dead-letter topic (Ctrl+C to stop)
docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic order-events.DLT --from-beginning \
  --formatter-property print.key=true

# Why each DLT message failed, one line per message, in the same order. Spring adds headers to
# each DLT record, including a long stack trace, so this keeps only the cause's exception class.
docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 --topic order-events.DLT --from-beginning \
  --formatter-property print.headers=true --timeout-ms 5000 \
  | grep -ao 'kafka_dlt-exception-cause-fqcn:[^,]*'

# The consumer's position on each partition; LAG = messages not yet processed
docker compose exec kafka /opt/kafka/bin/kafka-consumer-groups.sh \
  --bootstrap-server localhost:9092 --describe --group inventory-service
```

The console consumers used here have no consumer group of their own, so running them doesn't affect inventory-service. With `--timeout-ms`, a consumer exits once no new message arrives for that long, and prints `TimeoutException` and `Processed a total of N messages`. That is normal, not an error.

---

## Failure drills

Each drill shows one guarantee in practice. Start with both containers and both services running, as in the sections above. The drills use product `3333…`, which has plenty of stock, unless they say otherwise.

### Drill 1: Kafka is down

**Shows:** orders are accepted while Kafka is down, and their events are delivered later, in order.

1. Stop Kafka:
   ```bash
   docker compose stop kafka
   ```
2. Create three orders. Each still returns `201`:
   ```bash
   for i in 1 2 3; do
     curl -s -o /dev/null -w '%{http_code}\n' -X POST localhost:8081/orders \
       -H 'Content-Type: application/json' \
       -d '{"productId":"33333333-3333-3333-3333-333333333333","quantity":1}'
   done
   ```
3. Wait about 15 seconds. order-service logs `Failed to publish outbox event … stopping this batch` every few seconds. Check the outbox:
   ```bash
   docker compose exec postgres psql -U app -d orders \
     -c "select id, published_at, attempts, regexp_replace(last_error, '^.* <- ', '') as root_cause
         from outbox where published_at is null order by id;"
   ```
   `last_error` holds Spring's exception, then `<-`, then the underlying cause. The query shows only the cause.

   **Expected:** three unpublished rows. The oldest has `attempts` > 0 and an error such as `TimeoutException: Topic order-events not present in metadata after 5000 ms`. The other two have `attempts = 0`, because the batch stops at the first failure.
4. Start Kafka again:
   ```bash
   docker compose start kafka
   ```
5. Within about 20 seconds, run the query from step 3 again. **Expected:** no rows. The order-service log shows the three events published in their original order, and inventory-service logs three `RESERVED` lines.

### Drill 2: the consumer is down

**Shows:** events wait in Kafka while the consumer is down, and it catches up without duplicates.

1. Stop inventory-service with `Ctrl+C` in its terminal.
2. Create three orders, using the loop from Drill 1, step 2.
3. Look at the consumer group:
   ```bash
   docker compose exec kafka /opt/kafka/bin/kafka-consumer-groups.sh \
     --bootstrap-server localhost:9092 --describe --group inventory-service
   ```
   **Expected:** the `LAG` column adds up to 3. (Kafka may also say the group has no active members, because the service is stopped.)
4. Count the reservations, to compare later:
   ```bash
   docker compose exec postgres psql -U app -d inventory \
     -c "select count(*) from inventory_reservations;"
   ```
5. Start inventory-service again:
   ```bash
   ./mvnw -pl inventory-service spring-boot:run
   ```
6. Run steps 3 and 4 again. **Expected:** every `LAG` is `0`, and there are exactly 3 more reservations.

### Drill 3: the same event is delivered twice

**Shows:** a duplicate event has no effect. This is what makes at-least-once delivery safe.

1. Show the latest events, with key and value separated by `|`. Wait a few seconds for it to finish:
   ```bash
   docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
     --bootstrap-server localhost:9092 --topic order-events --from-beginning \
     --formatter-property print.key=true --formatter-property key.separator='|' \
     --timeout-ms 5000 | tail -1
   ```
   Copy the whole output line (`<orderId>|{"eventId": …}`), and note the `orderId`.
2. Check the reservation and stock before:
   ```bash
   docker compose exec postgres psql -U app -d inventory \
     -c "select count(*) from inventory_reservations;" -c "select * from inventory;"
   ```
3. Send the copied line again:
   ```bash
   docker compose exec kafka /opt/kafka/bin/kafka-console-producer.sh \
     --bootstrap-server localhost:9092 --topic order-events \
     --reader-property parse.key=true --reader-property key.separator='|'
   ```
   Paste the line, press Enter, then `Ctrl+D` to exit.
4. **Expected:** inventory-service logs `Event … already processed, duplicate skipped`. Run the queries from step 2 again: the reservation count and the stock are unchanged.

### Drill 4: not enough stock

**Shows:** a business failure is saved as data. It is not an error, so it is not retried and doesn't go to the DLT.

1. Order product `2222…`, which has no stock:
   ```bash
   curl -s -X POST localhost:8081/orders -H 'Content-Type: application/json' \
     -d '{"productId":"22222222-2222-2222-2222-222222222222","quantity":1}'
   ```
2. **Expected:** inventory-service logs `FAILED x1 of product 22222222-… (INSUFFICIENT_STOCK)` once, with no retries. Then check:
   ```bash
   docker compose exec postgres psql -U app -d inventory \
     -c "select order_id, status, failure_reason from inventory_reservations
         where product_id = '22222222-2222-2222-2222-222222222222';" \
     -c "select * from inventory where product_id = '22222222-2222-2222-2222-222222222222';"
   ```
   The reservation is `FAILED` / `INSUFFICIENT_STOCK`, and the stock is still 0 available, 0 reserved.
3. The order's ID does not appear on the DLT (use the first DLT command in [Kafka commands](#kafka-commands) and check the keys), and inventory-service logs no `Sending … to order-events.DLT` line.

### Drill 5: a poison message

**Shows:** a message that can never be processed goes to the DLT, and messages behind it are still processed.

1. Send a message that isn't JSON:
   ```bash
   docker compose exec kafka /opt/kafka/bin/kafka-console-producer.sh \
     --bootstrap-server localhost:9092 --topic order-events \
     --reader-property parse.key=true --reader-property key.separator=:
   ```
   Type `poison-1:not-json`, press Enter, then `Ctrl+D`.
2. **Expected:** inventory-service logs one line straight away, with no retries before it:
   ```
   WARN … Sending order-events-<partition> offset <n> (key poison-1) to order-events.DLT:
   tools.jackson.core.exc.StreamReadException: Unrecognized token 'not': …
   ```
   (For a temporary error, such as the database being down, the same line appears only after 3 retries, about 3 seconds later.)
3. Read the DLT:
   ```bash
   docker compose exec kafka /opt/kafka/bin/kafka-console-consumer.sh \
     --bootstrap-server localhost:9092 --topic order-events.DLT --from-beginning \
     --formatter-property print.key=true --timeout-ms 5000
   ```
   **Expected:** a record with key `poison-1` and value `not-json`, exactly as it was sent. The second DLT command in [Kafka commands](#kafka-commands) shows the cause saved with it: `tools.jackson.core.exc.StreamReadException`.
4. Create a normal order (as in the walkthrough). It is still reserved, and the consumer group's `LAG` is `0` on every partition.

---

## Automated checks

### Tests

```bash
./mvnw verify
```

This runs the unit tests and the integration tests (`*IT`) of both services. The integration tests start their own Postgres and Kafka with Testcontainers, so they don't need `docker compose`, but they do need Docker. To run one service's tests: `./mvnw -pl inventory-service verify`.

### End-to-end script

With the containers and both services running:

```bash
./scripts/e2e.sh
```

It places one order that should be reserved and one that should fail for lack of stock. It then checks each step in the databases with `psql`, and prints `PASS` or `FAIL` for each check.

---

## Resetting everything

```bash
docker compose down -v
```

This removes both containers and the Postgres data volume. Kafka has no volume, so its topics and consumer offsets go too. The next `docker compose up -d --wait` starts with empty databases, and the services recreate their tables, seed data and topics when they start.

`docker compose stop` / `start` keeps all data.

---

## Troubleshooting

| Problem | Fix |
|---|---|
| `port is already allocated` for 5432 or 9092 | Another Postgres or Kafka is running locally. Find it with `lsof -i :5432`, and stop it. Alternatively, change the host port in `docker-compose.yml` (e.g. `"5433:5432"`) and the `url` / `bootstrap-servers` in both `application.yml` files. |
| A service fails with `Connection refused` to `localhost:5432` or `:9092` | The containers aren't running or aren't healthy yet. Run `docker compose up -d --wait`. |
| `database "orders" does not exist` | The Postgres volume was created before the init script ran. Reset with `docker compose down -v`. |
| Tests fail with `Could not find a valid Docker environment` | Docker isn't running, or Testcontainers can't find its socket (common with Colima). Check `docker ps`. For Colima, set `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock` and `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`. |
| Orders for product `1111…` all come back `FAILED` | Its 10 units have been reserved. Use `3333…`, or reset. |
| inventory-service reserves old orders when it first starts | Expected. The consumer group starts from the oldest message (`auto-offset-reset: earliest`), so it processes everything already on the topic. |
