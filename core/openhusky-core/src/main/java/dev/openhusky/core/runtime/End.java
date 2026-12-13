package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.StopReason;

record End(RunTerminationReason reason, StopReason stop) implements Exit {}
