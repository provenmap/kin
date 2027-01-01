---
title: Why it is called Kin
description: "The view of the future behind the name: AI agents, robots and people as different members of one family that shares work."
---

Kin, as in blood relatives: different, but family.

A workflow in this library can give work to an AI agent, a robot or a person. The library calls all three [participants](participants.md) and gives them work the same way. This page is the thinking behind that choice. It is our view, not a description of a feature.

## Two views of the future

**Ray Kurzweil** argues in *The Singularity Is Near* (2005) and *The Singularity Is Nearer* (2024) that technology improves at an accelerating rate, and that the result is a merger: human and machine intelligence end up as parts of one thing. In his account the machine is not a rival species. It is a continuation of us.

**Yuval Noah Harari** argues in *Sapiens* (2011) that people came to run the planet because they can cooperate in very large numbers, and that they do it through shared stories and shared records: money, law, the ledger, the file. In *Homo Deus* (2016) and *Nexus* (2024) he adds the warning. Intelligence is separating from consciousness, and AI is the first technology that makes decisions of its own. It is a new member of the network, and nothing guarantees that the network stays one people can read or correct.

They disagree about how it ends. They agree on what is happening: the line between the work people do and the work machines do is going away.

## What we take from each

From Kurzweil: do not build a wall between the three. A `task` node asks for a capability, not for a person or a machine. The assignment policy picks who takes it. When an agent becomes able to do a step a person does today, the policy changes and the workflow graph stays the same.

From Harari: a family that cooperates needs a record every member can trust, and the newest member must not be the only one who can read it. Every model call, tool call and decision is [recorded before the next step starts](durability.md), and it can be [replayed](replay.md) later by a person who wants to know why something happened.

## Different

Family does not mean the same. The library keeps the differences where they matter:

- An AI agent answers in seconds and cannot decline. A person can take days and can decline, and a declined task never comes back to them.
- A person's entity offers tasks and records decisions. It never acts for the person.
- Nothing a robot does is recorded as done until the robot reports it.
- In a replay an agent is asked again. What a robot or a person did is read from the record.

## But family

Kin owe each other an account of what they did. In this library that is the journal: one record, in your own Postgres, of what every agent, robot and person was asked and what each one answered.

We think more work will be shared this way as agents and robots take on more of it. The name is a bet on the version of that future in which the three stay answerable to each other.
