plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "pekko-agents"

// Durable Agents: an open-source Java library, built on Apache Pekko.
// It lives in this repository as a set of modules until its API settles
// (see docs/Durable Agents for Apache Pekko functional spec.md, "Release plan").
val durableAgentsModules = mapOf(
    "durable-agents-core" to "durable-agents/core",
    "durable-agents-postgres" to "durable-agents/postgres",
    "durable-agents-langchain4j" to "durable-agents/langchain4j",
    "durable-agents-mcp" to "durable-agents/mcp",
    "durable-agents-grpc" to "durable-agents/grpc",
    "durable-agents-governance" to "durable-agents/governance",
    "durable-agents-viewer" to "durable-agents/viewer",
    "durable-agents-console" to "durable-agents/console",
    "durable-agents-spring-boot-starter" to "durable-agents/spring-boot-starter",
    "durable-agents-spring-boot-sample" to "durable-agents/spring-boot-sample",
    "durable-agents-example" to "durable-agents/example",
)
durableAgentsModules.forEach { (name, dir) ->
    include(name)
    project(":$name").projectDir = file(dir)
}

// The Java code shown on the documentation site. Not published.
include("docs-snippets")
project(":docs-snippets").projectDir = file("website/snippets")
