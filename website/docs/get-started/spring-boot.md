---
title: Use it with Spring Boot
description: "Add the starter, point Spring at Postgres, write @AgentTool methods on beans, and deploy one instance or several."
---

The starter runs the runtime inside a Spring Boot application. It uses the application's Postgres, turns public `@AgentTool` methods on beans into tools, and starts and stops with the application. You write no Pekko code and no Pekko settings.

It needs Spring Boot 4.2 and Java 21. Native images are not supported.

:::warning[One instance at a time, unless you turn clustering on]
A second instance on the same database waits for the first to stop, then fails to start. Deploy by stopping the old instance before starting the new one. On Kubernetes that is `strategy: Recreate` on the Deployment; the default rolling update leaves the new pod waiting for the old one. To run several instances, see [Several instances](#several-instances).
:::

## 1. Add the starter

```kotlin title="build.gradle.kts"
dependencies {
    implementation("com.provenmap.durableagents:durable-agents-spring-boot-starter:0.1.0-SNAPSHOT")
    // To call models through LangChain4j. Leave these out if you define your own ModelGateway bean.
    implementation("com.provenmap.durableagents:durable-agents-langchain4j:0.1.0-SNAPSHOT")
    runtimeOnly("dev.langchain4j:langchain4j-ollama:1.25.0")
}

tasks.withType<JavaCompile> {
    options.compilerArgs.add("-parameters")   // tool arguments take their names from your parameters
}
```

The modules are not on Maven Central yet: [install them from source](add-to-your-project.md) first.

## 2. Point Spring at Postgres

```properties title="application.properties"
spring.datasource.url=jdbc:postgresql://localhost:5432/shop
spring.datasource.username=shop
spring.datasource.password=...
```

The runtime reads the same address. It also works with Spring Boot's Testcontainers and Docker Compose support, because it takes the address from `JdbcConnectionDetails`.

The library keeps its tables in a schema of its own, `durable_agents`, and creates them at start. Your tables and your migration tool's history are not touched. It opens its own connections, at most 10, in addition to your pool.

## 3. Write tools on beans

```java title="OrderTools.java" file="../../durable-agents/spring-boot-sample/src/main/java/com/provenmap/durableagents/sample/OrderTools.java"
```

Every public `@AgentTool` method on a singleton bean becomes a tool. `@Transactional` and security annotations still apply: the starter reads the annotation from your class and calls the method through Spring's proxy.

If a bean is proxied by an interface and the tool method is not on that interface, startup fails and names the method. Put the method on the interface, or let Spring proxy the class.

## 4. Define an agent

```java title="SupportAgent.java" file="../../durable-agents/spring-boot-sample/src/main/java/com/provenmap/durableagents/sample/SupportAgent.java"
```

An agent can use only the tools it lists. The `scriptedModel` bean stands in for a model so that the sample needs no API key; leave it out and the starter finds models by name, such as `ollama:llama3.2` or `openai:gpt-4o-mini`.

## 5. Call it

```java title="SupportController.java" file="../../durable-agents/spring-boot-sample/src/main/java/com/provenmap/durableagents/sample/SupportController.java"
```

Inject `DurableAgents` anywhere. A tool may depend on a service that depends on `DurableAgents`.

The sample is in `durable-agents/spring-boot-sample`. Run it against a local Postgres:

```bash
./gradlew :durable-agents-spring-boot-sample:bootRun
curl -d "Where is order R-1042?" localhost:8080/support/customer-7
```

Stop it, start it again, and ask `Which order did I ask about?`. The session was rebuilt from Postgres.

## What the starter picks up

| From the application | Used for |
| --- | --- |
| `JdbcConnectionDetails` | The database |
| Public `@AgentTool` methods on singleton beans | Tools |
| `ToolRegistry` bean | Tools registered by hand. Tools from beans are added to it |
| `AgentDefinition`, `Skill`, `AgentProfile`, `Trigger`, `EventSource`, `RuntimeExtension` beans | Registered as they are |
| `ModelGateway`, `PriceTable`, `PersonDirectory`, `DurableAgentsListener`, `OpenTelemetry` bean | Used if there is one |
| `DurableAgentsCustomizer` bean | A callback with the runtime's builder, for everything else |
| `Storage` bean | Replaces the database from `spring.datasource.*` |

Without a `ModelGateway` bean and without `durable-agents-langchain4j`, startup fails and says what to add.

If the application defines its own `DurableAgents` bean, the starter does nothing.

These beans are created before the tool beans, so a trigger, listener or customizer must not need a tool bean or `DurableAgents` in its constructor. Use `ObjectProvider<DurableAgents>` or `@Lazy` there.

## Settings

| Property | Default | |
| --- | --- | --- |
| `durable-agents.enabled` | `true` | |
| `durable-agents.schema` | `durable_agents` | The Postgres schema of the library's tables |
| `durable-agents.create-tables` | `true` | Turn it off when a migration tool applies `DurableAgentsSchema.sql("durable_agents")` |
| `durable-agents.pool.max-size` | `10` | Connections, in addition to the application's own pool |
| `durable-agents.wait-for-other-instance` | `60s` | How long startup waits for another instance to stop |
| `durable-agents.ollama.base-url` | `http://localhost:11434` | For models named `ollama:<model>` |
| `durable-agents.openai.api-key` | None | For models named `openai:<model>` |
| `durable-agents.cluster.enabled` | `false` | [Several instances](#several-instances) |
| `durable-agents.cluster.port` | `7355` | The port instances talk to each other on |
| `durable-agents.cluster.hostname` | This machine's address | The address other instances reach this one at |

Library settings such as `durable-agents.ask-timeout` are not Spring properties. Set them in an `application.conf`, or with `builder.setting(...)` in a `DurableAgentsCustomizer`. See [Configuration](../reference/configuration.md).

## Start and stop

The runtime starts after every bean exists, so after Flyway or Liquibase have run, and before the web server accepts requests.

It stops after the web server has finished its open requests (`server.shutdown=graceful`, Spring Boot's default) and before the database pool closes. Tool calls that are still running get 20 seconds to finish, so that their results are recorded. A call that does not finish in time is treated as after a crash: it is made again if the tool is read-only or idempotent, and goes to a person otherwise.

## Health

With Actuator present, the health check `durableAgents` is up while the runtime runs and holds its lease on the database, or its place in the cluster. If the runtime stops itself, for instance because it could not reach the database for 20 seconds, the check goes down so that the platform restarts the application.

## One instance

Without clustering, one instance runs on a database. The instance holds a lease in table `durable_agents_owner`: 30 seconds, renewed every 5, timed by the database's clock.

| Event | What happens |
| --- | --- |
| A second instance starts | It waits up to `wait-for-other-instance`, then fails and names the instance that holds the lease |
| The instance stops normally | It gives the lease up at once. The next one starts without waiting |
| The instance is killed | The next one starts when the lease runs out, within 30 seconds |
| The instance cannot renew for 20 seconds | It stops its own runtime, 10 seconds before another could take over |

**What the lease does not cover.** A process frozen for longer than 30 seconds can wake while another instance runs. The journal refuses its writes, but a call to an outside system that it had already begun can still complete. Tools that change something should use the [idempotency key](../concepts/durability.md).

## Several instances

```properties title="application.properties"
durable-agents.cluster.enabled=true
durable-agents.cluster.port=7355
```

Each instance writes its address and a heartbeat to table `durable_agents_node` and finds the others there. Nothing but Postgres is needed. Sessions and workflows are spread over the instances; when one stops, its work carries on on the others.

- Every instance must be able to reach every other on the cluster port. On a host that does not allow this, run one instance.
- The port must not be reachable from outside. Encryption between instances is a Pekko setting; see [Clustering](../operate/clustering.md).
- Run three or more. When instances lose sight of each other, the side with the majority carries on and the other stops. Of two instances, neither is a majority.
- Every instance on a database has clustering on, or none has. An instance with the other setting does not start.
- Rolling updates work: an instance that stops hands its sessions to the others.

## Testing

Spring keeps test contexts open between test classes. With one instance at a time, a second context on the same database waits for the lease and then fails.

- Give each context its own database, or its own `durable-agents.schema`.
- Or set `durable-agents.enabled=false` in tests that do not need agents.

To test agents without a model, define a `ModelGateway` bean with `ScriptedModelGateway`, as the sample does. See [Testing](../guides/testing.mdx).
