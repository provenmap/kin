---
title: Clustering
description: "Run agents and workflows on several nodes: what every node needs, settings, and deploying a new version."
---

On a cluster, sessions and workflow instances are spread over the nodes. When a node stops, its entities start on the others and carry on from their events.

There are two ways to form the cluster. With the simple start, the instances find each other through Postgres. With your own actor system, you join nodes the Pekko way.

## With the simple start

```java
DurableAgents.on(Postgres.at(url, user, password))
        .cluster(null, 7355)     // this machine's address, port 7355
        ...
        .start();
```

In Spring Boot: `durable-agents.cluster.enabled=true`.

Each instance writes its address and a heartbeat to table `durable_agents_node`. A starting instance reads the live ones there and joins them; the oldest forms the cluster if there is none yet. Instances that start together take turns with a database lock, so they cannot form two clusters.

- Every instance must be able to reach every other on the port. On a host that does not allow this, run one instance.
- The port must not be reachable from outside. For TLS between instances, see Pekko's documentation; the settings go in `application.conf`.
- The split-brain resolver is set to `keep-majority`. Run three or more instances: of two, neither is a majority.
- Every instance on a database has clustering on, or none has. An instance with the other setting waits, then fails.
- An instance that cannot write its heartbeat for 20 seconds stops its own runtime.
- A killed instance stays listed for up to 30 seconds. An instance that starts in that time waits for it to drop off the list.

## With your own actor system

### What every node needs

- The same agents, tools, skills, triggers, external handlers and [extensions](../reference/modules.md).
- The same database for the journal **and** the payload store.
- An actor system in the same Pekko cluster.

Leave out `.singleNode()`, which makes a node form a cluster by itself. Join nodes with seed nodes or Pekko Management, as for any [Pekko cluster](https://pekko.apache.org/docs/pekko/current/typed/cluster.html).

`runtime.extensionDifferences()` lists nodes that run different extensions. It should be empty. A difference is also logged as an error.

### Settings

```properties title="application.conf"
pekko {
  actor.provider = cluster
  remote.artery.canonical {
    hostname = "10.0.0.11"
    port = 7355
  }
  cluster {
    seed-nodes = ["pekko://shop@10.0.0.11:7355", "pekko://shop@10.0.0.12:7355"]
    downing-provider-class = "org.apache.pekko.cluster.sbr.SplitBrainResolverProvider"
    split-brain-resolver.active-strategy = keep-majority
  }
}
```

**Always configure a downing provider.** Without one, entities on a crashed node are not started elsewhere.

Pekko's remoting port must be reachable only by other nodes. See Pekko's documentation for TLS between nodes.

## Run agents on some nodes only

`.role("agents")` on the builder keeps sessions and workflows on cluster members with that role. Other nodes can still call them.

## Deploying a new version

An instance that stops in an orderly way finishes its running tool calls (up to `durable-agents.shutdown-wait`, 20 seconds) and hands its sessions to the others. `Agents.ask` sends its turn again every 5 seconds until the answer comes, because a message can be lost while a session moves; a session ignores a repeat of a turn it is running. A test starts three instances of the Spring Boot sample, kills one in the middle of its work, and then replaces each in turn while requests keep coming: every accepted request is answered.

Nodes run mixed versions during a rolling deploy. To change an agent, register the new version **beside** the old one, so that nodes agree on both. Remove the old version in a later deploy, once no open turn uses it.

## In a small cluster

The example runs three nodes on one machine and changes two settings so that the demo recovers quickly: `split-brain-resolver.stable-after = 5s`, and the sharding coordinator's `write-majority-plus` and `read-majority-plus` set to `0`. Its `Main.java` explains why. For production, start from Pekko's defaults.
