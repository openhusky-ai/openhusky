package dev.openhusky.core.runtime;

import java.time.Duration;

record Denied(String type, String reason, Duration retryAfter) implements Exit {}
