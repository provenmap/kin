---
title: Postgres
description: "Keep the journal, snapshots and payloads in one Postgres database: connection settings, tables and backups."
---

`durable-agents-postgres` keeps the journal, snapshots and payloads in one Postgres database, through `pekko-persistence-r2dbc`.

## The simple start

```java
try (DurableAgents runtime = DurableAgents.on(Postgres.at("jdbc:postgresql://db.internal:5432/shop", user, password))
        .modelGateway(models)
        .agent(support)
        .start()) {
    ...
}
```

`Postgres.at` takes a `jdbc:postgresql://` or `r2dbc:postgresql://` address.

- `sslmode`, `sslrootcert` and `currentSchema` are carried over to the library's connections. `ssl=true` is read as `sslmode=verify-full`, as the JDBC driver reads it.
- Any other parameter is not used. A warning names it.
- An address with several hosts is refused.
- The password is never logged.

| Option | Default | |
| --- | --- | --- |
| `.schema(name)` | `durable_agents` | The schema of the library's tables. Empty puts them on the search path |
| `.createTables(false)` | Created at start | For a migration tool: apply `DurableAgentsSchema.sql("durable_agents")` |
| `.poolMaxSize(n)` | 10 | The library's own connections |

In a Spring Boot application the [starter](../get-started/spring-boot.md) does this from `spring.datasource.*`.

### Its own schema

The tables are in the schema `durable_agents`, for two reasons. `snapshot` and `event_journal` are ordinary names that could clash with your tables. And Flyway refuses to start on a schema that has tables but no Flyway history, so tables in `public` could break your first migration.

### One instance at a time

One instance runs on a database, unless [clustering](clustering.md) is on. The instance holds a 30-second lease in `durable_agents_owner`, renewed every 5 seconds and timed by the database's clock.

- A second instance waits up to 60 seconds (`.waitForOtherInstance(...)`), then fails and names the holder.
- A normal stop releases the lease at once. After a kill, the next instance starts within 30 seconds.
- An instance that cannot renew for 20 seconds stops its own runtime, 10 seconds before another could take over.

When deploying, stop the old instance before starting the new one. On Kubernetes that is `strategy: Recreate`.

A process frozen for longer than the lease can wake while another instance runs. The journal refuses its writes, but a call to an outside system that it had already begun can still complete. Tools that change something should use the idempotency key.

## With your own actor system

```java file="src/test/java/guides/Setups.java#postgres"
```

`PostgresConfig` must come before your own configuration, as above. On a single node, add `.singleNode()` to the builder. See [Already using Pekko](../get-started/already-using-pekko.md).

`PostgresConfig.fromEnvironment()` reads these. The defaults suit local development only.

| Variable | Default |
| --- | --- |
| `DURABLE_AGENTS_DB_HOST` | `localhost` |
| `DURABLE_AGENTS_DB_PORT` | `5432` |
| `DURABLE_AGENTS_DB_NAME` | `postgres` |
| `DURABLE_AGENTS_DB_USER` | `postgres` |
| `DURABLE_AGENTS_DB_PASSWORD` | `postgres` |

To read them from somewhere else, call `PostgresConfig.forDatabase(host, port, database, user, password)`. Set pool size and TLS with the plugin's own settings, under `pekko.persistence.r2dbc.connection-factory`.

`DurableAgentsSchema.create(...)` creates what is missing and is safe on every start. If your team runs migrations with a tool, take the script from `DurableAgentsSchema.sql()` and give the application a user that cannot change tables.

## Tables

| Table | Holds |
| --- | --- |
| `event_journal` | Events. Append-only |
| `snapshot` | Snapshots, so that long sessions recover quickly |
| `durable_state` | Used by the R2DBC plugin |
| `durable_agents_payload` | Text: prompts, replies, tool inputs and outputs. Erased by data subject |
| `durable_agents_owner` | The simple start's lease: one row, naming the instance that runs |
| `durable_agents_node` | The simple start with clustering: one row for each running instance |

## Back up both parts together

Events refer to payloads. A restore that brings back one without the other leaves sessions with missing text, which cannot be replayed or continued.

A restore also brings back payloads you erased since the backup. Erase those subjects again.

## Other databases

The journal can be any Pekko Persistence plugin that supports the queries you use. For payloads, implement `PayloadStore`. The default in-memory store works in one JVM only and loses everything on restart.

## For development

`DevPostgres.startTemporary()` starts an embedded Postgres on a free port. Pass it to `DurableAgents.on(...)` as it is. `DevPostgres.start(dataDir, port)` keeps its data between runs. It needs `io.zonky.test:embedded-postgres` and the Postgres JDBC driver at run time.
