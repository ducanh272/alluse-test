-- Runs once, the first time the Postgres container starts with an empty data volume.
-- Each service owns its own database.
CREATE DATABASE "orders";
CREATE DATABASE inventory;
