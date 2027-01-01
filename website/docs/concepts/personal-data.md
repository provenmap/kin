---
title: Personal data
description: "How text is kept out of the event journal, so that one person's data can be erased."
---

A journal is append-only, so personal data must not get into it. Kin keeps text and events apart.

| Store | Holds | Erasable |
| --- | --- | --- |
| Journal | Ids, step names, versions, token counts, costs, and a reference and hash for each payload | No |
| Payload store | Prompts, replies, tool arguments and results, workflow state, task details | Yes, by data subject |

## Name the subject

Payloads are erased by subject, so say who the work is about:

- `AskOptions.defaults().subject("customer-7")` for a turn
- `StartOptions.defaults().subject("customer-7")` for a workflow
- `.subject("payload.customerId")` on a trigger

When a hook replaces an input, a tool's arguments or a tool's result, both versions are stored under the same subject.

Payloads stored without a subject cannot be found by one.

**Ids are recorded.** Session ids, instance ids, subject ids and event keys go into the journal. Use opaque ids, never an email address or a name.

## Erase

```java
runtime.erase("customer-9");
```

This deletes the subject's payloads and returns how many there were. The journal is untouched. A turn that was open fails with `ERASED`, and the session can no longer be replayed. With [governance](../operate/governance.mdx), erasing needs the admin role, the subject id typed again and a reason, and is written to the audit log.

## What else sees the text

- **Model providers and tools** receive what you send them.
- **The dev viewer** hides payloads unless you turn them on.
- **The console** shows task details, because people need them to decide. `withPayloads(false)` hides them.
- **Activity notices** carry ids, names, counts and costs only.

The Postgres payload store writes plain rows. It does not encrypt them; use your database's encryption if you need it.
