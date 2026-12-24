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

Only `core` is required. [Modules](../reference/modules.md) lists the rest. Each brings its own dependencies through its POM.

If your application already uses Pekko, import `pekko-bom` so that every Pekko module resolves to one version. The library is built with Pekko 1.7, and Pekko refuses to start with mixed versions.

## 3. Compile with parameter names

Tool arguments take their names from your Java parameters, so compile with `-parameters`:

```kotlin title="build.gradle.kts"
tasks.withType<JavaCompile> {
    options.compilerArgs.add("-parameters")
}
```

## 4. Configure Pekko

Sessions and workflows are cluster-sharded entities, so the actor system uses the cluster provider even on one node.

```properties title="src/main/resources/application.conf" file="src/main/resources/application.conf"
```

Port `0` picks a free port, which suits a single node. [Clustering](../operate/clustering.md) covers more than one.

Next: [write your first agent](first-agent.mdx).
