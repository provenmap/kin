---
title: Add it to your project
description: "Build the modules from source, install them in your local Maven repository, and add them to a Gradle project."
---

The modules are not on Maven Central yet. Build them from source and install them in your machine's local Maven repository.

## 1. Install the modules

You need Java 21. From the root of the repository:

```bash
./gradlew publishToMavenLocal
```

This writes every library module to `~/.m2/repository` with the version `0.1.0-SNAPSHOT`.

## 2. Depend on them

```kotlin title="build.gradle.kts"
repositories {
    mavenLocal()
    mavenCentral()
}

dependencies {
    implementation("com.provenmap.durableagents:durable-agents-core:0.1.0-SNAPSHOT")
    implementation("com.provenmap.durableagents:durable-agents-postgres:0.1.0-SNAPSHOT")
    implementation("com.provenmap.durableagents:durable-agents-langchain4j:0.1.0-SNAPSHOT")
}
```

`core` and `postgres` are what the first agent needs. [Modules](../reference/modules.md) lists the rest. Each brings its own dependencies through its POM.

A Spring Boot application adds `durable-agents-spring-boot-starter` instead of `core` and `postgres`: see [Use it with Spring Boot](spring-boot.md).

You need no Pekko settings. If your application already runs Pekko, see [Already using Pekko](already-using-pekko.md).

## 3. Compile with parameter names

Tool arguments take their names from your Java parameters, so compile with `-parameters`:

```kotlin title="build.gradle.kts"
tasks.withType<JavaCompile> {
    options.compilerArgs.add("-parameters")
}
```

Next: [write your first agent](first-agent.mdx).
