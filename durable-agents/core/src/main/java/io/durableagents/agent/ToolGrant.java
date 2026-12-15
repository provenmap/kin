package io.durableagents.agent;

import io.durableagents.approval.ApprovalRule;

/** A tool an agent may call, with its permission scope and approval rule. */
public record ToolGrant(String tool, String scope, ApprovalRule approval) {}
