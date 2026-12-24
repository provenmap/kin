---
name: refund-desk
version: "1"
description: Refund rules for the returns desk, and the refund tool
settings:
  limit: { type: number, default: 100, description: Largest refund without finance }
tools:
  - lookup_order
  - name: issue_refund
    approval: above
    condition: args.amount > settings.limit
    role: finance
    timeout: PT4H
    escalateTo: finance-leads
---
Refund only delivered orders. Refunds above {{settings.limit}} need finance.
