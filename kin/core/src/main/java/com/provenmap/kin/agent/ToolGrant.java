package com.provenmap.kin.agent;

import com.provenmap.kin.approval.ApprovalRule;

/** A tool an agent may call, with its permission scope and approval rule. */
public record ToolGrant(String tool, String scope, ApprovalRule approval) {}
