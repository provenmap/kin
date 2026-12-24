package com.provenmap.durableagents.agent;

import com.provenmap.durableagents.approval.ApprovalRule;

/** A tool an agent may call, with its permission scope and approval rule. */
public record ToolGrant(String tool, String scope, ApprovalRule approval) {}
