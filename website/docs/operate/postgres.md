---
title: Postgres
description: "Keep the journal, snapshots and payloads in one Postgres database: connection settings, tables and backups."
---

`durable-agents-postgres` keeps the journal, snapshots and payloads in one Postgres database, through `pekko-persistence-r2dbc`.

```java file="src/test/java/guides/Setups.java#postgres"
```

`PostgresConfig` must come before your own configuration, as above. On a single node, add `.singleNode()` to the builder.

## Connection settings

`PostgresConfig.fromEnvironment()` reads these. The defaults suit local development only.

| Variable | Default |
| --- | --- |
| `DURABLE_AGENTS_DB_HOST` | `localhost` |
| `DURABLE_AGENTS_DB_PORT` | `5432` |
| `DURABLE_AGENTS_DB_NAME` | `postgres` |
| `DURABLE_AGENTS_DB_USER` | `postgres` |
| `DURABLE_AGENTS_DB_PASSWORD` | `postgres` |

To read them from somewhere else, call `PostgresConfig.forDatabase(host, port, database, user, password)`. Set pool size and TLS with the plugin's own settings, under `pekko.persistence.r2dbc.connection-factory`.

## Tables

`DurableAgentsSchema.create(...)` creates what is missing and is safe on every start. If your team runs migrations with a tool, take the script from `DurableAgentsSchema.sql()` and give the application a user that cannot change tables.

| Table | Holds |
| --- | --- |
| `event_journal` | Events. Append-only |
| `snapshot` | Snapshots, so that long sessions recover quickly |
| `durable_state` | Used by the R2DBC plugin |
| `durable_agents_payload` | Text: prompts, replies, tool inputs and outputs. Erased by data subject |

## Back up both parts together

Events refer to payloads. A restore that brings back one without the other leaves sessions with missing text, which cannot be replayed or continued.

A restore also brings back payloads you erased since the backup. Erase those subjects again.

## Other databases

The journal can be any Pekko Persistence plugin that supports the queries you use. For payloads, implement `PayloadStore`. The default in-memory store works in one JVM only and loses everything on restart.

## For development

`DevPostgres.startTemporary()` starts an embedded Postgres on a free port. `DevPostgres.start(dataDir, port)` keeps its data between runs. It needs `io.zonky.test:embedded-postgres` and the Postgres JDBC driver at run time.
