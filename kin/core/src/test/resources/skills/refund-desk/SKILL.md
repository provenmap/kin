---
name: refund-desk
version: "2"
description: Refund rules for the returns desk, and the refund tool
license: Apache-2.0
allowed-tools: Read
settings:
  limit: { type: number, default: 100, description: Largest refund without finance }
  currency: EUR
tools:
  - lookup_order
  - name: issue_refund
    approval: above
    condition: args.amount > settings.limit
    role: finance
    timeout: PT4H
    escalateTo: finance-leads
---
Refund only delivered orders. Refunds above {{settings.limit}} {{settings.currency}} need finance.

Read `reference/rules.md` with read_skill_resource when a case is unclear.
