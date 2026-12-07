package dev.openhusky.sandbox.instabox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.openhusky.sandbox.SandboxException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Package-private collaborator managing InstaBox machine lifecycle transitions, activity leases,
 * and 409 conflict auto-wake decisions under an exclusive {@link ReentrantLock}.
 */
final class InstaBoxMachineLifecycle {

    private static final Logger log = LoggerFactory.getLogger(InstaBoxMachineLifecycle.class);
    private static final int MAX_LIFECYCLE_TRANSITIONS = 5;

    private final InstaBoxWireClient wireClient;
    private final String machineId;
    private final String encodedMachineId;
    private final boolean autoWakeOnConflict;
    private final ReentrantLock lifecycleLock = new ReentrantLock();

    InstaBoxMachineLifecycle(
            InstaBoxWireClient wireClient,
            String machineId,
            String encodedMachineId,
            boolean autoWakeOnConflict
    ) {
        this.wireClient = Objects.requireNonNull(wireClient, "wireClient");
        this.machineId = Objects.requireNonNull(machineId, "machineId");
        this.encodedMachineId = Objects.requireNonNull(encodedMachineId, "encodedMachineId");
        this.autoWakeOnConflict = autoWakeOnConflict;
    }

    boolean isRunning() {
        return wireClient.getMachine(machineId).isRunning();
    }

    void suspend() {
        lifecycleLock.lock();
        try {
            InstaBoxWireClient.MachineInfo current = wireClient.getMachine(machineId);
            String state = current.state().toLowerCase(Locale.ROOT);
            if ("suspended".equals(state) || "stopped".equals(state)) {
                return;
            }
            if ("suspending".equals(state)) {
                if (current.operationId() != null) {
                    waitOperationSuccess(current.operationId(), "suspend");
                }
                return;
            }
            if ("deleting".equals(state) || "deleted".equals(state) || "error".equals(state)) {
                throw new SandboxException("Cannot suspend InstaBox machine '" + machineId + "' in state '" + state + "'");
            }

            HttpRequest req = wireClient.newRequest(
                            "/v1/machines/" + encodedMachineId + "/suspend",
                            wireClient.requestTimeout())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header(InstaBoxWireClient.HEADER_IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                    .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = wireClient.sendString(req);
            int status = resp.statusCode();
            if (status == 200 || status == 204) {
                return;
            }
            if (status == 202) {
                InstaBoxWireClient.OperationInfo op = InstaBoxWireClient.parseOperation(
                        InstaBoxWireClient.parseJson(resp.body(), "suspend machine response"));
                waitOperationSuccess(op, "suspend");
                return;
            }
            if (status == 409) {
                InstaBoxWireClient.ApiError err = InstaBoxWireClient.parseError(resp.body());
                if (err.operationId() != null) {
                    waitOperationSuccess(err.operationId(), "suspend");
                    return;
                }
                InstaBoxWireClient.MachineInfo refreshed = wireClient.getMachine(machineId);
                if ("suspended".equalsIgnoreCase(refreshed.state()) || "stopped".equalsIgnoreCase(refreshed.state())) {
                    return;
                }
            }
            throw InstaBoxWireClient.apiException("suspend machine '" + machineId + "'", status, resp.body());
        } finally {
            lifecycleLock.unlock();
        }
    }

    void ensureRunning(InstaBoxWireClient.MachineInfo initial) {
        lifecycleLock.lock();
        try {
            InstaBoxWireClient.MachineInfo current = initial;
            for (int step = 0; step < MAX_LIFECYCLE_TRANSITIONS; step++) {
                InstaBoxWireClient.MachineInfo m = current != null ? current : wireClient.getMachine(machineId);
                current = null;
                String state = m.state().toLowerCase(Locale.ROOT);
                if ("running".equals(state)) {
                    return;
                }
                if ("creating".equals(state) || "starting".equals(state) || "resuming".equals(state)
                        || "suspending".equals(state) || "stopping".equals(state)) {
                    if (m.operationId() != null) {
                        InstaBoxWireClient.OperationInfo op = wireClient.pollOperation(
                                m.operationId(), wireClient.operationTimeout());
                        if (op.isFailed()) {
                            throw new SandboxException("InstaBox operation '" + op.id()
                                    + "' failed while waiting for machine '" + machineId + "': " + op.errorSummary());
                        }
                        if (op.machine() != null && op.machine().isRunning()) {
                            return;
                        }
                        current = op.machine();
                    } else {
                        sleepQuietly(200L);
                    }
                    continue;
                }
                if ("suspended".equals(state) || "paused".equals(state)) {
                    if (m.autoSuspendedAt() != null && tryWake()) {
                        return;
                    }
                    current = triggerLifecycleTransition("resume");
                    continue;
                }
                if ("stopped".equals(state)) {
                    current = triggerLifecycleTransition("start");
                    continue;
                }
                throw new SandboxException("Cannot wake/resume InstaBox machine '" + machineId
                        + "' in terminal state '" + state + "'");
            }
            if (!wireClient.getMachine(machineId).isRunning()) {
                throw new SandboxException("InstaBox machine '" + machineId
                        + "' did not reach running state after lifecycle transitions");
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    Instant acquireActivityLease(String leaseId, int ttlSeconds) {
        if (leaseId == null || leaseId.isBlank()) {
            throw new IllegalArgumentException("leaseId must not be blank");
        }
        if (ttlSeconds < 0 || ttlSeconds > 3600) {
            throw new IllegalArgumentException("ttlSeconds must be between 0 and 3600");
        }
        ObjectNode body = InstaBoxWireClient.mapper().createObjectNode();
        body.put("ttlSeconds", ttlSeconds);
        String payload = InstaBoxWireClient.writeJson(body);
        String path = "/v1/machines/" + encodedMachineId + "/activity-leases/"
                + InstaBoxWireClient.urlEncodePathSegment(leaseId.trim());

        for (int attempt = 0; attempt < 2; attempt++) {
            HttpRequest req = wireClient.newRequest(path, wireClient.requestTimeout())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = wireClient.sendString(req);
            if (resp.statusCode() == 200) {
                JsonNode root = InstaBoxWireClient.parseJson(resp.body(), "activity lease response");
                Instant expiresAt = InstaBoxWireClient.parseInstantOrNull(
                        InstaBoxWireClient.textOrNull(root, "expiresAt"));
                return expiresAt != null ? expiresAt : Instant.now().plusSeconds(ttlSeconds == 0 ? 300L : ttlSeconds);
            }
            if (attempt == 0 && shouldAutoWake(resp.statusCode(), resp.body())) {
                ensureRunning(null);
                continue;
            }
            throw InstaBoxWireClient.apiException("acquire activity lease '" + leaseId + "'",
                    resp.statusCode(), resp.body());
        }
        throw new SandboxException("Failed to acquire activity lease '" + leaseId + "' after retry");
    }

    void releaseActivityLease(String leaseId) {
        if (leaseId == null || leaseId.isBlank()) {
            throw new IllegalArgumentException("leaseId must not be blank");
        }
        String path = "/v1/machines/" + encodedMachineId + "/activity-leases/"
                + InstaBoxWireClient.urlEncodePathSegment(leaseId.trim());
        HttpRequest req = wireClient.newRequest(path, wireClient.requestTimeout())
                .header("Accept", "application/json")
                .DELETE()
                .build();
        HttpResponse<String> resp = wireClient.sendString(req);
        int status = resp.statusCode();
        if (status == 200 || status == 204 || status == 404) {
            return;
        }
        throw InstaBoxWireClient.apiException("release activity lease '" + leaseId + "'", status, resp.body());
    }

    boolean shouldAutoWake(int statusCode, String body) {
        if (!autoWakeOnConflict || statusCode != 409) {
            return false;
        }
        return shouldAutoWakeError(InstaBoxWireClient.parseError(body));
    }

    boolean shouldAutoWakeError(InstaBoxWireClient.ApiError err) {
        if (!autoWakeOnConflict) {
            return false;
        }
        if ("machine_not_running".equalsIgnoreCase(err.code())) {
            return true;
        }
        return "operation_conflict".equalsIgnoreCase(err.code()) && err.operationId() != null;
    }

    private boolean tryWake() {
        HttpRequest req = wireClient.newRequest(
                        "/v1/machines/" + encodedMachineId + "/wake",
                        wireClient.operationTimeout())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = wireClient.sendString(req);
        if (resp.statusCode() == 200) {
            InstaBoxWireClient.MachineInfo woken = InstaBoxWireClient.parseMachine(
                    InstaBoxWireClient.parseJson(resp.body(), "wake machine response"));
            return woken.isRunning();
        }
        if (resp.statusCode() == 409) {
            InstaBoxWireClient.ApiError err = InstaBoxWireClient.parseError(resp.body());
            if (err.operationId() != null) {
                InstaBoxWireClient.OperationInfo op = wireClient.pollOperation(
                        err.operationId(), wireClient.operationTimeout());
                if (op.isFailed()) {
                    throw new SandboxException("InstaBox wake operation '" + op.id() + "' failed: " + op.errorSummary());
                }
                return op.machine() != null && op.machine().isRunning();
            }
            // Manual suspend returns 409 on /wake; caller falls back to /resume.
            return false;
        }
        log.debug("InstaBox /wake returned HTTP {} for '{}'; falling back to /resume", resp.statusCode(), machineId);
        return false;
    }

    private InstaBoxWireClient.MachineInfo triggerLifecycleTransition(String action) {
        HttpRequest req = wireClient.newRequest(
                        "/v1/machines/" + encodedMachineId + "/" + action,
                        wireClient.requestTimeout())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header(InstaBoxWireClient.HEADER_IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString("{}", StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = wireClient.sendString(req);
        int status = resp.statusCode();
        if (status == 200) {
            JsonNode root = InstaBoxWireClient.parseJson(resp.body(), action + " machine response");
            return root.has("state") && root.has("id") && !root.has("machineId")
                    ? InstaBoxWireClient.parseMachine(root)
                    : null;
        }
        if (status == 202) {
            InstaBoxWireClient.OperationInfo op = InstaBoxWireClient.parseOperation(
                    InstaBoxWireClient.parseJson(resp.body(), action + " machine response"));
            InstaBoxWireClient.OperationInfo completed = waitOperationSuccess(op, action);
            return completed.machine();
        }
        if (status == 409) {
            InstaBoxWireClient.ApiError err = InstaBoxWireClient.parseError(resp.body());
            if (err.operationId() != null) {
                InstaBoxWireClient.OperationInfo completed = waitOperationSuccess(err.operationId(), action);
                return completed.machine();
            }
            return null;
        }
        throw InstaBoxWireClient.apiException(action + " machine '" + machineId + "'", status, resp.body());
    }

    private InstaBoxWireClient.OperationInfo waitOperationSuccess(String operationId, String action) {
        InstaBoxWireClient.OperationInfo op = wireClient.pollOperation(operationId, wireClient.operationTimeout());
        if (op.isFailed()) {
            throw new SandboxException("InstaBox " + action + " operation '" + op.id() + "' failed: " + op.errorSummary());
        }
        return op;
    }

    private InstaBoxWireClient.OperationInfo waitOperationSuccess(
            InstaBoxWireClient.OperationInfo initial,
            String action
    ) {
        InstaBoxWireClient.OperationInfo op = initial.isTerminal()
                ? initial
                : wireClient.pollOperation(initial.id(), wireClient.operationTimeout());
        if (op.isFailed()) {
            throw new SandboxException("InstaBox " + action + " operation '" + op.id() + "' failed: " + op.errorSummary());
        }
        return op;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SandboxException("Interrupted while waiting for InstaBox machine state", e);
        }
    }
}
