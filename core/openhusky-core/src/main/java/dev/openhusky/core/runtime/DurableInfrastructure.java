package dev.openhusky.core.runtime;

import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.TurnStore;

import java.time.Clock;
import java.util.Objects;

/**
 * Non-owning references to a runtime namespace, its turn queue and its tool journal.
 * All components, including the runtime approval store, are required. Bind this bundle
 * to the agent before creating a {@link DurableTurnRuntime} to enforce session isolation.
 */
public record DurableInfrastructure(
        RuntimeInfrastructure runtime,
        TurnStore turnStore,
        ToolExecutionJournal toolExecutionJournal
) {
    public DurableInfrastructure {
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(turnStore, "turnStore");
        Objects.requireNonNull(toolExecutionJournal, "toolExecutionJournal");
    }

    public static Builder builder(RuntimeInfrastructure runtime) {
        return new Builder(runtime);
    }

    /** Creates a process-local namespace with no persistence across restarts. */
    public static DurableInfrastructure inMemory() {
        return inMemory(Clock.systemUTC());
    }

    /**
     * Uses the supplied clock for leases, approvals, turns, journal entries and default worker retention.
     * The worker attaches the runtime control plane when it binds the turn store.
     */
    public static DurableInfrastructure inMemory(Clock clock) {
        var base = RuntimeInfrastructure.inMemory(Objects.requireNonNull(clock, "clock"));
        var turns = new InMemoryTurnStore(base.leaseManager(), base.sessionStore(), base.approvalStore(), clock);
        return new DurableInfrastructure(base, turns, new InMemoryToolExecutionJournal(turns, base.sessionStore(), clock));
    }

    /** Adds durable storage references to an existing runtime namespace. */
    public static final class Builder {
        private final RuntimeInfrastructure runtime;
        private TurnStore turnStore;
        private ToolExecutionJournal toolExecutionJournal;

        private Builder(RuntimeInfrastructure runtime) {
            this.runtime = runtime;
        }

        public Builder turnStore(TurnStore turnStore) {
            this.turnStore = turnStore;
            return this;
        }

        public Builder toolExecutionJournal(ToolExecutionJournal toolExecutionJournal) {
            this.toolExecutionJournal = toolExecutionJournal;
            return this;
        }

        public DurableInfrastructure build() {
            return new DurableInfrastructure(runtime, turnStore, toolExecutionJournal);
        }
    }
}
