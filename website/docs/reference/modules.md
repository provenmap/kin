---
title: Modules
description: "Every library module, what to add it for, and what it needs."
---

All modules have the group `com.provenmap.durableagents` and the same version.

| Module | Add it for | Needs |
| --- | --- | --- |
| `durable-agents-core` | Agents, tools, approvals, budgets, workflows, participants, replay | |
| `durable-agents-postgres` | Journal, snapshots and payloads in Postgres, and `Postgres.at(...)` for the simple start | core |
| `durable-agents-spring-boot-starter` | [Spring Boot applications](../get-started/spring-boot.md) | core, postgres, Spring Boot 4.2 |
| `durable-agents-langchain4j` | Models through LangChain4j | core, and the LangChain4j module of each provider |
| `durable-agents-mcp` | Using and publishing MCP tools | core |
| `durable-agents-grpc` | Tools written in other languages | core |
| `durable-agents-viewer` | The [dev viewer](../operate/dev-viewer.mdx) | core |
| `durable-agents-governance` | [Policy, roles and audit](../operate/governance.mdx) | core |
| `durable-agents-console` | The [console](../operate/console.mdx) | governance |

`durable-agents-example` and `durable-agents-spring-boot-sample` are applications and are not published.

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
