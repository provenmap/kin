---
title: Durability rules
description: "What survives a crash, what runs again, and what your tools must do about it."
---

These rules say what survives a crash, what runs again, and what your tools must do.

## The rules

1. **Record before moving on.** A model or tool result is stored before the next step starts.
2. **Never ask again on recovery.** Recorded results are read from the journal, not requested again.
3. **Mark the start, then the finish.** Before an outside call, its start is stored. After a crash, a call with a start and no finish has an unknown outcome, and the table below applies.
4. **Every tool call has an idempotency key.** It stays the same when the call is retried.
5. **Versions are recorded.** Each turn names its agent version, prompt version and model.
6. **Replay changes nothing.** It never calls a real tool and never writes business events.
7. **Personal data stays out of events.** Text goes to the [payload store](personal-data.md).

## What happens to work in flight

| When the node stopped during | On recovery |
| --- | --- |
| A model call | The call is made again. It costs tokens and changes nothing outside |
| A read-only or idempotent tool call | The call is made again with the same key |
| Any other tool call | It is not repeated. A person gets a task to say whether it happened: mark it done, run it again, or fail it |
| A wait for a person, timer or event | The wait continues |
| An external task | It is sent again with the same task id |

A tool call that times out is treated the same way: its outcome is unknown, so only a read-only or idempotent tool is tried again.

When the runtime stops in an orderly way, running tool calls get 20 seconds (`durable-agents.shutdown-wait`) to finish first, and sessions start no new one. A deploy then leaves nothing for a person to sort out unless a call runs longer than that.

Tokens streamed to a caller are not stored one by one. If a call is made again mid-stream, `onDiscardPartial` tells the caller to drop the partial text.

## What your tools must do

A call can reach your system more than once. The library sends the same key each time. The effect happens once only if the receiver ignores a key it has already handled.

- Mark a tool `idempotent = true` only when its receiver does that.
- Mark a tool `readOnly = true` only when it changes nothing.
- An external task handler must ignore a task id it already has.

## How this is tested

The suite crashes entities during model calls, tool calls, waits and plans, and checks what runs again. One test restarts the whole actor system on Postgres. Killing a JVM in a cluster is shown by the example's **Stop node** button and has no automated test yet; see [Limits](../reference/limits.md).
