---
title: Clustering
description: "Run agents and workflows on several nodes: what every node needs, settings, and deploying a new version."
---

On a cluster, sessions and workflow instances are spread over the nodes. When a node stops, its entities start on the others and carry on from their events.

## What every node needs

- The same agents, tools, skills, triggers, external handlers and [extensions](../reference/modules.md).
- The same database for the journal **and** the payload store.
- An actor system in the same Pekko cluster.

Leave out `.singleNode()`, which makes a node form a cluster by itself. Join nodes with seed nodes or Pekko Management, as for any [Pekko cluster](https://pekko.apache.org/docs/pekko/current/typed/cluster.html).

`runtime.extensionDifferences()` lists nodes that run different extensions. It should be empty. A difference is also logged as an error.

## Settings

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

Nodes run mixed versions during a rolling deploy. To change an agent, register the new version **beside** the old one, so that nodes agree on both. Remove the old version in a later deploy, once no open turn uses it.

## In a small cluster

The example runs three nodes on one machine and changes two settings so that the demo recovers quickly: `split-brain-resolver.stable-after = 5s`, and the sharding coordinator's `write-majority-plus` and `read-majority-plus` set to `0`. Its `Main.java` explains why. For production, start from Pekko's defaults.
