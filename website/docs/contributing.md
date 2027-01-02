---
title: Contributing
description: "Build and test the library, find your way around the repository, and change this documentation."
---

## Build and test

You need Java 17 to 27 to run Gradle 9.9.4. The build compiles and tests with Java 21, and Gradle downloads a JDK 21 if it finds none.

```bash
./gradlew test
```

If `java` is not on your `PATH`, set `JAVA_HOME` to your JDK first. For Homebrew's `openjdk@21` on an Apple silicon Mac:

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
```

The Postgres tests start their own embedded Postgres. Add `--rerun` to run tests again when nothing has changed.

To run one module, use `./gradlew :kin-core:test`.

## Find your way around

| Directory | Holds |
| --- | --- |
| `kin/<module>` | One directory per [module](reference/modules.md) |
| `kin/console/frontend` | The console's page: TypeScript, Preact and Vite |
| `docs` | Design notes and plans, kept as a record. They are not user documentation |
| `website` | This site |

The console's built page is committed, so building the library needs no Node. After changing the frontend, run `npm test` and `npm run build` in `kin/console/frontend`, and commit the result. The tests cover the rules the workflow editor uses to change a graph. They need Node 22.18 or later, which runs TypeScript directly.

## Change the documentation

```bash
./gradlew apiDocs        # writes the Java API pages; needed before the first site build
cd website
npm ci
npm start                # http://localhost:3000, reloads as you edit
npm run build            # what CI runs: also checks every link
```

**Java on these pages is real code.** It lives in `website/snippets`, where Gradle compiles it and runs most of it as tests. A page names a file and a region:

````md
```java file="src/test/java/guides/AgentGuideTest.java#tools"
```
````

Mark the region in the source with `// docs:start:tools` and `// docs:end:tools`. A name that does not exist fails the site build. Run the snippets with `./gradlew :docs-snippets:test`.

Short fragments may be typed straight into a page. Use a region for anything a reader would copy.

## Style

- Say what the library does, in plain words, with the real names of classes and settings.
- State a limit where the reader will meet it, and list it in [Limits](reference/limits.md).
- Use absolute claims only when a test shows them.
