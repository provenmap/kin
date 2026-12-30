# Simple start and Spring Boot starter

Status: built on 2026-12-29, all three milestones, with the recommendation taken for each row of "Decisions to confirm". The decisions are still open for review. "What was built" at the end lists where the code differs from this plan. Code and settings marked **new** did not exist before.

A Java developer should be able to add the library, point it at Postgres and run an agent without learning Pekko. Today they need an actor system, cluster settings and a schema call before their first agent.

This plan adds two things:

1. **A simple start.** The library creates and closes its own actor system.
2. **A Spring Boot starter.** It uses the application's database, finds `@AgentTool` methods on beans, and starts and stops with the application.

Teams that already run Pekko keep `DurableAgents.builder(system)`. The journal format and the way agents and workflows run do not change.

## What it looks like

### Plain Java

```java
try (DurableAgents runtime = DurableAgents.on(Postgres.at(url, user, password))      // new
        .modelGateway(models)
        .tools(new ToolRegistry().registerAnnotated(new OrderTools()))
        .agent(support)
        .start()) {
    runtime.agents().ask("support", "customer-7", "Where is order R-1042?");
}
```

`DevPostgres` can be passed to `on(...)` too, for a first run without a database.

### Spring Boot

```kotlin
implementation("com.provenmap.durableagents:durable-agents-spring-boot-starter:<version>")   // new
implementation("com.provenmap.durableagents:durable-agents-langchain4j:<version>")           // optional
```

```java
@Service
class OrderTools {
    @AgentTool(description = "Looks up an order", readOnly = true, idempotent = true)
    public Order lookupOrder(String orderId) { ... }
}

@Configuration
class SupportAgent {
    @Bean
    AgentDefinition support() {
        return AgentDefinition.builder("support", "1")
                .prompt("support", "1", "You help customers with their orders.")
                .model("ollama:llama3.2")
                .tool("lookup_order")
                .build();
    }
}
```

Inject `DurableAgents` anywhere to call an agent. The database comes from `spring.datasource.*`.

## What we tried

Two trials on a scratch copy of commit `edda1be`, on 2026-12-29. No code in this repository was changed.

**A packaged Spring Boot 4.2.1 application works.** It ran from its executable jar with the library's current dependencies.

| Check | Result |
| --- | --- |
| Start, run a tool, answer, stop | Works. About 3 seconds in total, of which stopping took about 1 |
| Second run | The session's history was still there |
| `registerAnnotated` on a bean with `@Transactional` | **Fails**: "has no public @AgentTool methods". Spring's proxy class does not carry the annotation |
| Annotation read from the real class, call made through the proxy | Works, and the tool ran inside its transaction |

**Two single-node applications on one database do not work.** This is what a second replica, or the overlap in a rolling deploy, would do today with `.singleNode()`.

| Check | Result |
| --- | --- |
| New application starts while the old one is running a tool | The new one takes the session over and asks a person what happened. The old one's result is refused by the journal, and its caller gets no answer |
| Both applications use the same session in turn | One of four calls got no answer |

The journal was not corrupted: its primary key refused the second writer. But a refund could complete with its result lost. A simple start makes this mistake easy, so preventing it is part of this plan.

## Design: the simple start

### Storage

`Storage` (**new**, in core) holds what a database module has to provide: settings, tables, the payload store and the single-instance guard. `Postgres.at(...)` (**new**, in `durable-agents-postgres`) implements it, so core still does not depend on Postgres.

`Postgres.at` accepts `jdbc:postgresql://` and `r2dbc:postgresql://` addresses. It carries over `sslmode`, `sslrootcert` and `currentSchema`. It refuses an address with several hosts, and logs a warning naming any other parameter it does not use. It never logs the password.

### Its own schema

The simple start keeps its tables in a Postgres schema called `durable_agents`. Two reasons:

- `snapshot` and `event_journal` are ordinary names that could clash with an application's tables.
- Flyway refuses to start on a schema that already has tables but no Flyway history. Tables in `public` could break an application's first migration.

The Pekko plugin already has a schema setting. The payload store and `DurableAgentsSchema` use unqualified names and need one. `builder(system)` keeps today's behaviour, so existing installations are not moved.

### Build, then start

`start()` does everything at once today. It is split in two:

- `build()` (**new**) returns the `DurableAgents` object. No session or workflow runs yet, and calling an agent fails with "not started".
- `start()` takes the guard, creates missing tables, joins the cluster and starts work. On the builder, `start()` still does both.

Spring needs the split. A service can inject `DurableAgents`, and a tool can inject that service. Work left over from the last run must also wait until every bean exists and migrations have run.

### Closing

`DurableAgents` becomes `AutoCloseable`. If the library created the actor system, `close()` stops it and releases the guard. If the application created it, `close()` leaves it running.

### Settings

An `application.conf` still works and overrides the library's defaults. The storage settings and the cluster provider always win, because the library cannot run without them.

## Design: one instance at a time

The simple start runs as a cluster of one, with a guard in the database (**new**, table `durable_agents_owner`).

1. Starting takes a 30-second lease, timed by the database's clock, and renews it every 5 seconds.
2. If another instance holds the lease, the new one waits up to 60 seconds. Then it fails, naming the holder and explaining the choices: stop the other instance, or turn clustering on.
3. If an instance cannot renew for 20 seconds, it stops its own runtime. That is 10 seconds before anyone else can take over.
4. A normal stop releases the lease at once.

**What the guard does not cover.** A process frozen for longer than the lease can wake while another instance is running. The journal refuses its writes, but an outside call it had already begun can still complete. Tools that change something should use the idempotency key.

**Deploys.** With one instance, the old one must stop before the new one starts. On Kubernetes that is `strategy: Recreate`; the default rolling update would leave the new pod waiting for the old one. The documentation must say this on the first Spring page.

## Design: more than one instance

This uses the library's existing clustering. Only finding the other nodes is new, and it needs nothing beyond Postgres.

```properties
durable-agents.cluster.enabled=true
durable-agents.cluster.port=7355
```

Each node writes its address and a heartbeat to `durable_agents_node` (**new**). When a node starts, it takes a database lock and looks for live nodes. If there are some it joins them; if not, it forms the cluster. The lock means two nodes starting together cannot form two clusters.

- Nodes must be able to reach each other on the port. Hosts that do not allow this can only run one instance.
- The port must not be reachable from outside. Encryption between nodes stays a Pekko setting.
- The library sets the split-brain resolver to `keep-majority`, as in the clustering guide.
- An instance cannot join as a single node while a cluster is running, or the other way round. The guard checks for both.

## Design: the Spring Boot starter

One new module, `durable-agents-spring-boot-starter`. It depends on core and Postgres.

### What it picks up

| From the application | Used for |
| --- | --- |
| `JdbcConnectionDetails` | The database. This also covers Testcontainers and Docker Compose support in Spring Boot |
| Public `@AgentTool` methods on beans | Tools. An agent can still use only the tools it lists |
| `AgentDefinition`, `Skill`, `AgentProfile`, `Trigger`, `EventSource`, `RuntimeExtension` beans | Registered as they are |
| `ModelGateway`, `PriceTable`, `PersonDirectory`, `DurableAgentsListener`, `OpenTelemetry` bean | Used if there is one |
| `DurableAgentsCustomizer` bean (**new**) | A callback with the builder, for everything else |

Without a `ModelGateway` bean, and with `durable-agents-langchain4j` present, models are found by name through the existing `Models.byPrefix`. With neither, startup fails and says what to add.

If the application defines its own `DurableAgents` bean, the starter does nothing.

### Settings

| Property | Default |
| --- | --- |
| `durable-agents.enabled` | `true` |
| `durable-agents.schema` | `durable_agents` |
| `durable-agents.create-tables` | `true`. Turn it off when a migration tool applies `DurableAgentsSchema.sql()` |
| `durable-agents.pool.max-size` | `10`. These connections are in addition to the application's own pool |
| `durable-agents.wait-for-other-instance` | `60s` |
| `durable-agents.ollama.base-url` | `http://localhost:11434` |
| `durable-agents.openai.api-key` | None |
| `durable-agents.cluster.*` | Off |

### Tools behind proxies

The starter reads `@AgentTool` from the class behind the proxy and calls the method through the proxy, so `@Transactional` and security annotations still apply. If a bean is proxied by interface and the method is not on the interface, startup fails and names the method.

This needs a small addition to `ToolRegistry`: register an object using the annotations of a given class.

### Start and stop order

The runtime starts after all beans are created and before the web server accepts requests. It stops after the web server has finished its open requests and before the database pool closes. In Spring's terms, its lifecycle phase is just below `WebServerApplicationContext.START_STOP_LIFECYCLE_PHASE`.

A tool call that is still running when the application stops is treated as it is after a crash today: idempotent calls are repeated, others go to a person. Waiting for running calls before stopping would mean fewer questions after each deploy. It is listed below as a gap.

### Health

With Actuator present, a health check reports up when the runtime has started and holds its lease or its place in the cluster. If the runtime stops itself, the check goes down so that the platform can restart the application.

### Versions

Spring Boot 4.2, on Java 21. Spring Boot 3.5's free support ended on 2026-06-30, and 4.0's ends on 2026-12-31. 4.1 is supported until 2027-07-31 and should be added to the tests. Native images are not supported.

## Library gaps to fix with this

- **Read-only tools go to a person after a crash** unless they are also marked `idempotent`. The quickstart's `lookup_order` has this problem. A read-only call is safe to repeat, so it should be repeated.
- **No waiting for running tool calls at shutdown.** Add a limit, such as 20 seconds, in which new calls wait and running ones may finish.
- **`.singleNode()` has no guard** when the application brings its own actor system. Document it now; offer the guard there later.

## Milestones

| | Contents | Done when |
| --- | --- | --- |
| **1. Simple start** | `Storage`, `Postgres.at`, schema, `build()`, `close()`, the guard, read-only fix | The quickstart has no Pekko import. The two-application trials above become tests: the second instance waits, then takes over with no lost answer |
| **2. Spring Boot starter** | The module, tool scanning, lifecycle, health, a sample application | The sample runs from its packaged jar. Tests cover a `@Transactional` tool, a tool that injects `DurableAgents`, Flyway on an empty database, and stopping during a request |
| **3. Several instances** | `durable_agents_node`, cluster settings, waiting for calls at shutdown | Three copies of the sample form one cluster when started together. One is killed mid-task and its work carries on. A rolling deploy loses no answers |

Milestones 1 and 2 are needed for launch. The launch video of a stopped node can use the existing example, so it does not wait for milestone 3.

## Documentation changes

- The README opens with the simple start and Spring Boot. Pekko moves to "How it works" and "Already using Pekko".
- The title changes from "Durable Agents for Apache Pekko" to "Durable Agents for Java", with "built on Apache Pekko" below it. The Apache trademark notice stays.
- New page: "Use it with Spring Boot", including the deploy rule and a testing section.
- The testing section must cover one trap: Spring keeps test contexts open between test classes, so a second context on the same database would wait for the guard. Use one database per context, or set `durable-agents.enabled=false` in tests that do not need agents.

## Not in this plan

- Replacing Pekko, or a second storage engine.
- A model gateway for Spring AI. It would fit the existing `ModelGateway` interface and can follow if people ask.
- Starters for Quarkus or Micronaut.
- Starting the console or the dev viewer from the starter.
- Loading workflow files at startup.

## Decisions to confirm

| Decision | Recommendation | Otherwise |
| --- | --- | --- |
| Spring Boot 3 support | No, 4 only | A second module, because the database classes moved between 3 and 4 |
| Own database schema by default | Yes | Tables in `public`, with the Flyway problem described above |
| A second instance waits, then fails | Yes | Fail at once, which makes every quick restart after a crash fail |
| Launch before milestone 3 | Yes, and say plainly that the simple start runs one instance | Launch later, with several instances working |
| New title | "Durable Agents for Java" | Keep the current title, which speaks mainly to Pekko users |

## What was built

All three milestones are in the code, with tests.

| Milestone | Where | Tests |
| --- | --- | --- |
| 1. Simple start | `Storage`, `InstanceGuard` in core; `Postgres`, `PostgresInstanceGuard` in `durable-agents-postgres` | `SimpleStartTest`, `PostgresAddressTest`, and `repeatsAnUnfinishedReadOnlyToolCallWithoutAskingAPerson` in `AgentSessionTest` |
| 2. Spring Boot starter | `durable-agents/spring-boot-starter`, `durable-agents/spring-boot-sample` | `StarterTest`, `PackagedJarTest` |
| 3. Several instances | `ClusterNodes` in core; `PostgresClusterNodes` | `ClusterStartTest`, `ClusterJarTest` |

Where the code differs from the plan above:

- **`ssl=true` in the address is read as `sslmode=verify-full`**, as the JDBC driver reads it. Dropping it with a warning would have turned TLS off.
- **`Agents.ask` sends its turn again every 5 seconds until answered** (`durable-agents.ask-resend-interval`). The rolling-deploy test lost answers without it: a message to a session can be lost while the session moves to another node. A session already ignored a repeat of a running turn and answered a finished one from its record.
- **The starter turns Pekko's JVM shutdown hooks off** (`pekko.jvm-shutdown-hooks`). With them on, a node dropped out of the cluster the moment the JVM was asked to stop, while Spring was still finishing requests.
- **At shutdown, sessions hold new tool calls; workflows do not.** A workflow cannot tell a held tool step from one that was running, so its tool steps are only waited for.
- **Tables are created before the lease is taken**, under a database lock, because the lease has a table of its own.
- **The guard for `.singleNode()` with the application's own actor system is not built**, as planned. It is documented on "Already using Pekko".
- **Spring Boot 4.1 is not in the tests.** They run on 4.2.1 only.
- **The health check reports `instances`**, the number of instances this one sees running.
