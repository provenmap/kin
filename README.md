# Durable Agents for Apache Pekko

A Java 21 library that runs LLM agents and workflows as event-sourced, sharded [Apache Pekko](https://pekko.apache.org/) entities. Every model call, tool call and workflow step is recorded in your database before the next one starts, so work carries on after a crash and every decision can be replayed. It runs inside your application; there is no separate workflow server.

```java
DurableAgents runtime = DurableAgents.builder(system)
        .modelGateway(models)                                         // LangChain4j, or your own
        .payloadStore(PostgresPayloadStore.forSystem(system))
        .tools(new ToolRegistry().registerAnnotated(new MyTools()))   // methods marked @AgentTool
        .agent(AgentDefinition.builder("assistant", "1")
                .prompt("assistant", "1", "You help customers with their orders.")
                .model("ollama:llama3.2")
                .tool("lookup_order")
                .tool("issue_refund", ApprovalRule.above("args.amount > 50", "finance"))
                .build())
        .start();

runtime.agents().ask("assistant", "customer-7", "Where is order R-1042?");
```

The version is `0.1.0-SNAPSHOT`: the API may still change, and the modules are not on Maven Central yet.

## Try it

You need Java 21 (`brew install openjdk@21` on macOS).

```sh
./run-example.sh --manual      # start one request at a time and follow it
./run-example.sh --cluster 3   # three nodes, with "Stop node"
```

Then open http://127.0.0.1:8090/. It needs no API key and no database. Ctrl+C stops it and removes its data.

## Documentation

The documentation is in [website/docs](website/docs). To read it as a site:

```sh
./gradlew apiDocs
cd website && npm ci && npm start
```

- [Run the example](website/docs/get-started/run-the-example.md)
- [Add it to your project](website/docs/get-started/add-to-your-project.md), then [your first agent](website/docs/get-started/first-agent.mdx)
- [How it works](website/docs/concepts/how-it-works.md) and the [durability rules](website/docs/concepts/durability.md)
- [Modules](website/docs/reference/modules.md) and [limits](website/docs/reference/limits.md)
- [Contributing](website/docs/contributing.md): build, test, and change the docs

Design notes and specs are in [docs](docs), with a [demo script for the example](docs/example-walkthrough.md) and [what is built against the spec](docs/built-against-the-spec.md). They record decisions and are not user documentation.

## Licence

[Apache 2.0](LICENSE). Apache Pekko, Pekko and Apache are trademarks of the Apache Software Foundation, which does not endorse this project.
