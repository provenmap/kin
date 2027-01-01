plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "kin"

// Kin: an open-source Java library, built on Apache Pekko.
// It lives in this repository as a set of modules until its API settles
// (see docs/Kin functional spec.md, "Release plan").
val kinModules = mapOf(
    "kin-core" to "kin/core",
    "kin-postgres" to "kin/postgres",
    "kin-langchain4j" to "kin/langchain4j",
    "kin-mcp" to "kin/mcp",
    "kin-grpc" to "kin/grpc",
    "kin-robot-gateway" to "kin/robot-gateway",
    "kin-robot-testkit" to "kin/robot-testkit",
    "kin-vda5050" to "kin/vda5050",
    "kin-governance" to "kin/governance",
    "kin-viewer" to "kin/viewer",
    "kin-console" to "kin/console",
    "kin-console-mcp" to "kin/console-mcp",
    "kin-spring-boot-starter" to "kin/spring-boot-starter",
    "kin-spring-boot-sample" to "kin/spring-boot-sample",
    "kin-example" to "kin/example",
)
kinModules.forEach { (name, dir) ->
    include(name)
    project(":$name").projectDir = file(dir)
}

// The Java code shown on the documentation site. Not published.
include("docs-snippets")
project(":docs-snippets").projectDir = file("website/snippets")
