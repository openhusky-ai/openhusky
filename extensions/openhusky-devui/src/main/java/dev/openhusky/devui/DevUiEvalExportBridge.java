package dev.openhusky.devui;

import dev.openhusky.session.SessionEntry;

import java.util.List;

/**
 * Class-presence bridge to optional {@code dev.openhusky:openhusky-eval} exporters.
 * Never directly imports {@code dev.openhusky.eval.*} so JVM class verification succeeds even
 * when {@code openhusky-eval} is absent from the classpath.
 */
public final class DevUiEvalExportBridge {

    private static final String EVAL_EXPORTER_CLASS = "dev.openhusky.eval.SessionTrajectoryImporter";

    private final boolean available;

    public DevUiEvalExportBridge() {
        this(detectAvailable(DevUiEvalExportBridge.class.getClassLoader()));
    }

    /** Package-private constructor for deterministic offline HTTP 501 verification. */
    DevUiEvalExportBridge(boolean available) {
        this.available = available;
    }

    private static boolean detectAvailable(ClassLoader cl) {
        try {
            Class.forName(EVAL_EXPORTER_CLASS, false, cl);
            return true;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    public boolean isAvailable() {
        return available;
    }

    public DevUiDtos.ExportPayload exportCassette(String sessionId, String modelId, List<SessionEntry> branch) {
        ensureAvailable();
        return DevUiEvalExporter.exportCassette(sessionId, modelId, branch);
    }

    public DevUiDtos.ExportPayload exportEvalSet(
            String agentName,
            String sessionId,
            String modelId,
            List<SessionEntry> branch
    ) {
        ensureAvailable();
        return DevUiEvalExporter.exportEvalSet(agentName, sessionId, modelId, branch);
    }

    private void ensureAvailable() {
        if (!available) {
            throw new DevUiExceptions.DevUiCapabilityUnavailableException(
                    "Eval export requires optional dependency dev.openhusky:openhusky-eval on the classpath");
        }
    }
}
