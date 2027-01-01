---
title: Modules
description: "Every library module, what to add it for, and what it needs."
---

All modules have the group `com.provenmap.kin` and the same version.

| Module | Add it for | Needs |
| --- | --- | --- |
| `kin-core` | Agents, tools, approvals, budgets, workflows, participants, replay | |
| `kin-postgres` | Journal, snapshots and payloads in Postgres, and `Postgres.at(...)` for the simple start | core |
| `kin-spring-boot-starter` | [Spring Boot applications](../get-started/spring-boot.md) | core, postgres, Spring Boot 4.2 |
| `kin-langchain4j` | Models through LangChain4j | core, and the LangChain4j module of each provider |
| `kin-mcp` | Using and publishing MCP tools | core |
| `kin-grpc` | Tools written in other languages | core |
| `kin-robot-gateway` | [Robots that connect over gRPC](../guides/robots.mdx#connect-robots-over-grpc) | core |
| `kin-robot-testkit` | [A scripted robot for tests, and the development server](../guides/robots.mdx#test-with-a-scripted-robot) | robot-gateway |
| `kin-vda5050` | [AGVs that speak VDA 5050 over MQTT](../guides/vda5050.mdx) | core, Eclipse Paho unless you bring your own MQTT client |
| `kin-viewer` | The [dev viewer](../operate/dev-viewer.mdx) | core |
| `kin-governance` | [Policy, roles and audit](../operate/governance.mdx) | core |
| `kin-console` | The [console](../operate/console.mdx) | governance |
| `kin-console-mcp` | The [console's views and controls as MCP tools](../operate/console-mcp.mdx) | console, mcp |

`kin-example` and `kin-spring-boot-sample` are applications and are not published.

The [robot client libraries](../guides/robot-clients.mdx) for Python and Rust are in the repository's `clients` directory. They are not Gradle modules.

## Versions it is built with

| | Version |
| --- | --- |
| Java | 21 or later |
| Apache Pekko | 1.7.1, Scala 2.13 artifacts |
| Pekko HTTP | 1.4.2 |
| Pekko Persistence R2DBC | 1.2.0 |
| LangChain4j | 1.25.0 |
| Spring Boot (starter only) | 4.2.1 |

## Extensions

Governance plugs in through `.extension(...)` on the runtime's builder. The interface, `RuntimeExtension`, is public.
