# Kin

*Durable agents for Java, built on Apache Pekko.*

A Java 21 library that runs LLM agents and workflows. Every model call, tool call and workflow step is recorded in your Postgres before the next one starts, so work carries on after a crash and every decision can be replayed. It runs inside your application; there is no separate workflow server.

[Watch the three-minute film](https://youtu.be/WxX0PfjL95c): an agent, a workflow, a restart and a replay.

The name: a workflow can give work to an AI agent, a robot or a person, and the library treats all three as [participants](website/docs/concepts/participants.md). Kin, as in blood relatives: different, but family. We think more work will be shared this way as AI agents and robots take on more of it. [Why it is called Kin](website/docs/concepts/why-kin.md) has the longer version.

Add the library, point it at Postgres and run an agent:

```java
try (Kin runtime = Kin.on(Postgres.at(url, user, password))
        .modelGateway(models)                                         // LangChain4j, or your own
        .tools(new ToolRegistry().registerAnnotated(new OrderTools()))   // methods marked @AgentTool
        .agent(AgentDefinition.builder("support", "1")
                .systemPrompt("support", "1", "You help customers with their orders.")
                .model("ollama:llama3.2")
                .tool("lookup_order")
                .tool("issue_refund", ApprovalRule.above("args.amount > 50", "finance"))
                .build())
        .start()) {
    runtime.agents().ask("support", "customer-7", "Where is order R-1042?");
}
```

## With Spring Boot

```kotlin
implementation("com.provenmap.kin:kin-spring-boot-starter:0.1.0-SNAPSHOT")
implementation("com.provenmap.kin:kin-langchain4j:0.1.0-SNAPSHOT")   // optional
```

```java
@Service
class OrderTools {
    @AgentTool(description = "Looks up an order", readOnly = true)
    public Order lookupOrder(String orderId) { ... }
}

@Configuration
class SupportAgent {
    @Bean
    AgentDefinition support() {
        return AgentDefinition.builder("support", "1")
                .systemPrompt("support", "1", "You help customers with their orders.")
                .model("ollama:llama3.2")
                .tool("lookup_order")
                .build();
    }
}
```

Inject `Kin` anywhere to call an agent. The database comes from `spring.datasource.*`. It needs Spring Boot 4.2. See [Use it with Spring Boot](website/docs/get-started/spring-boot.md).

**One instance runs on a database at a time**, unless clustering is on. A second instance waits for the first to stop, then fails; when deploying, stop the old instance first (on Kubernetes, `strategy: Recreate`). To run several, set `kin.cluster.enabled=true`: the instances find each other through Postgres.

The version is `0.1.0-SNAPSHOT`: the API may still change, and the modules are not on Maven Central yet.

## Try it

You need Java 21 (`brew install openjdk@21` on macOS).

```sh
./run-example.sh --manual      # start one request at a time and follow it
./run-example.sh --cluster 3   # three nodes, with "Stop node"
```

Then open http://127.0.0.1:8090/. It needs no API key and no database. Ctrl+C stops it and removes its data.

## How it works

Agents and workflows are event-sourced, sharded [Apache Pekko](https://pekko.apache.org/) entities. The library creates and stops its own actor system, so an application needs no Pekko code or settings. Teams that already run Pekko pass their actor system with `Kin.builder(system)` and keep their cluster. The journal format is the same either way.

## Documentation

The documentation is in [website/docs](website/docs). To read it as a site:

```sh
./gradlew apiDocs
cd website && npm ci && npm start
```

- [Run the example](website/docs/get-started/run-the-example.md)
- [Add it to your project](website/docs/get-started/add-to-your-project.md), then [your first agent](website/docs/get-started/first-agent.mdx)
- [Use it with Spring Boot](website/docs/get-started/spring-boot.md)
- [How it works](website/docs/concepts/how-it-works.md) and the [durability rules](website/docs/concepts/durability.md)
- [Already using Pekko](website/docs/get-started/already-using-pekko.md): run it on your own actor system and cluster
- [Modules](website/docs/reference/modules.md) and [limits](website/docs/reference/limits.md)
- [Contributing](website/docs/contributing.md): build, test, and change the docs

Design notes and specs are in [docs](docs), with a [demo script for the example](docs/example-walkthrough.md) and [what is built against the spec](docs/built-against-the-spec.md). They record decisions and are not user documentation.

## Licence

[Apache 2.0](LICENSE). Apache Pekko, Pekko and Apache are trademarks of the Apache Software Foundation, which does not endorse this project.
