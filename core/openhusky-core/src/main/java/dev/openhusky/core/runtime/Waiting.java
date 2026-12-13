package dev.openhusky.core.runtime;

record Waiting(PendingApprovalInfo approval, String entryId) implements Exit {}
