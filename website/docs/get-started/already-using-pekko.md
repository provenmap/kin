---
title: Already using Pekko
description: "Run the runtime on your own actor system and cluster: settings, the builder, and what the simple start does for you that this does not."
---

If your application already runs Apache Pekko, give the runtime your actor system. It then runs on your cluster, with your settings, beside your own actors.

```java file="src/test/java/guides/Setups.java#postgres"
```

`PostgresConfig` must come before your own configuration, as above. The application stops the actor system; `runtime.close()` leaves it running.

## Configure Pekko

Sessions and workflows are cluster-sharded entities, so the actor system uses the cluster provider even on one node.

```properties title="src/main/resources/application.conf" file="src/main/resources/application.conf"
```

Port `0` picks a free port, which suits a single node. Add `.singleNode()` to the builder so that the node forms a cluster of one. [Clustering](../operate/clustering.md) covers more than one.

Import `pekko-bom` so that every Pekko module resolves to one version. The library is built with Pekko 1.7, and Pekko refuses to start with mixed versions.

## What is different from the simple start

| | `DurableAgents.on(storage)` | `DurableAgents.builder(system)` |
| --- | --- | --- |
| Actor system | Created and stopped by the library | Yours |
| Tables | In schema `durable_agents`, created at start | Where your settings point; call `DurableAgentsSchema.create(...)` |
| Payload store | Postgres | In memory unless you set `payloadStore(...)` |
| A second instance on the same database | Waits, then fails | **Not prevented** |
| Several instances | `.cluster(hostname, port)`: found through Postgres | Seed nodes or Pekko Management |

**`.singleNode()` has no guard.** Two single-node applications on one database both run. The journal refuses the second writer of a session, so nothing is corrupted, but a tool call can complete with its result lost, and its caller gets no answer. Run one, or form a cluster.

Existing installations keep their tables where they are. Nothing is moved.
