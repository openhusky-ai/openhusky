package dev.openhusky.core.runtime;

import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionStore;

import java.time.Clock;
import java.util.Objects;

/**
 * A non-owning set of session and coordination components for one storage namespace.
 * All four references are required. Use individual runtime settings for partial configuration.
 * This bundle alone does not enable durable execution.
 */
public record RuntimeInfrastructure(
        SessionStore sessionStore,
        SessionLeaseManager leaseManager,
        RunControlPlane controlPlane,
        ApprovalStore approvalStore
) {
    public RuntimeInfrastructure {
        Objects.requireNonNull(sessionStore, "sessionStore");
        Objects.requireNonNull(leaseManager, "leaseManager");
        Objects.requireNonNull(controlPlane, "controlPlane");
        Objects.requireNonNull(approvalStore, "approvalStore");
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Creates an isolated, process-local namespace. */
    public static RuntimeInfrastructure inMemory() {
        return inMemory(Clock.systemUTC());
    }

    static RuntimeInfrastructure inMemory(Clock clock) {
        var sessions = new InMemorySessionStore();
        return new RuntimeInfrastructure(sessions, new InMemorySessionLeaseManager(clock, sessions),
                new InMemoryRunControlPlane(), new InMemoryApprovalStore(clock));
    }

    /** Collects references without taking ownership of the supplied components. */
    public static final class Builder {
        private SessionStore sessionStore;
        private SessionLeaseManager leaseManager;
        private RunControlPlane controlPlane;
        private ApprovalStore approvalStore;

        private Builder() {}

        public Builder sessionStore(SessionStore sessionStore) {
            this.sessionStore = sessionStore;
            return this;
        }

        public Builder leaseManager(SessionLeaseManager leaseManager) {
            this.leaseManager = leaseManager;
            return this;
        }

        public Builder controlPlane(RunControlPlane controlPlane) {
            this.controlPlane = controlPlane;
            return this;
        }

        public Builder approvalStore(ApprovalStore approvalStore) {
            this.approvalStore = approvalStore;
            return this;
        }

        public RuntimeInfrastructure build() {
            return new RuntimeInfrastructure(sessionStore, leaseManager, controlPlane, approvalStore);
        }
    }
}
