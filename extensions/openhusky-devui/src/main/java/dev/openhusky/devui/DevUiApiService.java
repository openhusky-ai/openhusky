package dev.openhusky.devui;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.handoff.AgentProfile;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionQuery;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.SessionSummary;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Container-agnostic DevUI application service backing both standalone JDK HTTP
 * ({@link DevUiJdkHttpServer}) and Spring MVC ({@code OpenHuskyDevUiMvcController}).
 *
 * <p>NEVER depends on {@code com.sun.net.httpserver.*} or {@code jakarta.servlet.*}.</p>
 */
public final class DevUiApiService {

    public static final String VERSION = "0.8.0";

    private static final ObjectMapper JSON_MAPPER = ProviderConfig.sharedObjectMapper()
            .copy()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    public static ObjectMapper jsonMapper() {
        return JSON_MAPPER;
    }

    public record AgentRegistration(
            String name,
            AgentRuntime runtime,
            AgUiRunner runner,
            AgUiApprovalBroker approvalBroker
    ) {
        public AgentRegistration {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Agent name must not be blank");
            }
            runtime = Objects.requireNonNull(runtime, "runtime");
            runner = Objects.requireNonNull(runner, "runner");
        }
    }

    private final Map<String, AgentRegistration> agents;
    private final String defaultAgent;
    private final boolean readOnly;
    private final DevUiEvalExportBridge evalExportBridge;

    public DevUiApiService(
            Map<String, AgentRegistration> agents,
            String defaultAgent,
            boolean readOnly,
            DevUiEvalExportBridge evalExportBridge
    ) {
        Objects.requireNonNull(agents, "agents");
        if (agents.isEmpty()) {
            throw new IllegalArgumentException("At least one agent must be registered");
        }
        this.agents = Collections.unmodifiableMap(new LinkedHashMap<>(agents));
        if (defaultAgent != null && !defaultAgent.isBlank()) {
            if (!this.agents.containsKey(defaultAgent)) {
                throw new IllegalArgumentException("Unknown defaultAgent '" + defaultAgent + "'");
            }
            this.defaultAgent = defaultAgent;
        } else {
            this.defaultAgent = this.agents.keySet().iterator().next();
        }
        this.readOnly = readOnly;
        this.evalExportBridge = evalExportBridge != null ? evalExportBridge : new DevUiEvalExportBridge();
    }

    public boolean isReadOnly() {
        return readOnly;
    }

    public String defaultAgent() {
        return defaultAgent;
    }

    public AgentRegistration requireAgent(String agentName) {
        String effective = (agentName == null || agentName.isBlank()) ? defaultAgent : agentName.trim();
        AgentRegistration reg = agents.get(effective);
        if (reg == null) {
            throw new DevUiExceptions.DevUiNotFoundException("Unknown agent '" + effective + "'");
        }
        return reg;
    }

    public void requireWritable(String operation) {
        if (readOnly) {
            throw new DevUiExceptions.DevUiReadOnlyException(
                    "DevUI is running in read-only mode; '" + operation + "' is forbidden");
        }
    }

    public DevUiDtos.MetaDto getMeta() {
        List<DevUiDtos.AgentInfoDto> agentInfos = new ArrayList<>(agents.size());
        for (AgentRegistration reg : agents.values()) {
            AgentRuntime rt = reg.runtime();
            ModelSpec spec = rt.modelSpec();
            String modelId = spec != null ? spec.id() : "";
            String provider = spec != null ? spec.provider() : "";
            int contextWindow = spec != null ? spec.contextWindow() : 0;

            List<DevUiDtos.ProfileInfoDto> profiles = new ArrayList<>();
            for (AgentProfile p : rt.profiles().values()) {
                profiles.add(new DevUiDtos.ProfileInfoDto(
                        p.id(), p.displayName(), p.description(), p.sticky(), p.handoffTargets()));
            }
            List<DevUiDtos.ToolInfoDto> tools = new ArrayList<>();
            for (AgentTool tool : rt.tools().values()) {
                tools.add(new DevUiDtos.ToolInfoDto(
                        tool.spec().name(),
                        tool.spec().description(),
                        tool.readOnly(),
                        tool.executionMode().name()));
            }

            agentInfos.add(new DevUiDtos.AgentInfoDto(
                    reg.name(),
                    modelId,
                    provider,
                    contextWindow,
                    rt.approvalMode().name(),
                    rt.defaultProfileId(),
                    profiles,
                    tools
            ));
        }

        Map<String, Boolean> capabilities = new LinkedHashMap<>();
        capabilities.put("evalExport", evalExportBridge.isAvailable());
        capabilities.put("forkRewind", true);
        capabilities.put("hitlApprove", true);
        capabilities.put("stateDiff", true);
        capabilities.put("traceWaterfall", true);
        capabilities.put("compaction", true);
        capabilities.put("handoff", true);

        return new DevUiDtos.MetaDto(
                "openhusky-devui",
                VERSION,
                defaultAgent,
                readOnly,
                capabilities,
                agentInfos
        );
    }

    public List<DevUiDtos.SessionSummaryDto> listSessions(
            String agentName,
            Principal principal,
            String textQuery,
            int limit,
            int offset
    ) {
        AgentRegistration reg = requireAgent(agentName);
        Principal effective = principal != null ? principal : Principal.anonymous();
        int safeLimit = limit <= 0 ? 50 : Math.min(limit, 500);
        int safeOffset = Math.max(0, offset);

        SessionQuery.Builder qb = SessionQuery.builder()
                .limit(safeLimit)
                .offset(safeOffset)
                .includeForkedChildren(true);
        if (textQuery != null && !textQuery.isBlank()) {
            qb.textQuery(textQuery.trim());
        }

        List<SessionSummary> summaries = reg.runtime().listSessions(effective, qb.build());
        List<DevUiDtos.SessionSummaryDto> out = new ArrayList<>(summaries.size());
        for (SessionSummary s : summaries) {
            out.add(new DevUiDtos.SessionSummaryDto(
                    s.id(),
                    s.title(),
                    s.tenantId(),
                    s.principalId(),
                    s.createdAt(),
                    s.updatedAt(),
                    s.entryCount(),
                    s.parentSessionId(),
                    null
            ));
        }
        return List.copyOf(out);
    }

    public DevUiDtos.SessionSummaryDto createSession(String agentName, Principal principal, String title) {
        requireWritable("createSession");
        AgentRegistration reg = requireAgent(agentName);
        Principal effective = principal != null ? principal : Principal.anonymous();
        String sessionId = "devui-" + UUID.randomUUID().toString().substring(0, 8);
        String effectiveTitle = (title == null || title.isBlank()) ? "New Session" : title.trim();

        SessionHeader header = SessionHeader.builder(sessionId)
                .tenantId(effective.tenantId())
                .principalId(effective.id())
                .agentId(reg.name())
                .createdAt(Instant.now())
                .build();
        reg.runtime().sessionStore().create(header);
        if (title != null && !title.isBlank()) {
            reg.runtime().sessionStore().appendToLeaf(sessionId, parentId -> new SessionEntry.SessionInfoEntry(
                    UUID.randomUUID().toString(),
                    parentId,
                    Instant.now(),
                    effectiveTitle,
                    Map.of()
            ));
        }

        return new DevUiDtos.SessionSummaryDto(
                sessionId,
                effectiveTitle,
                header.tenantId(),
                header.principalId(),
                header.createdAt(),
                header.createdAt(),
                0,
                null,
                null
        );
    }

    public DevUiDtos.SessionDetailDto getSessionDetail(String agentName, String sessionId, Principal principal) {
        AgentRegistration reg = requireAgent(agentName);
        SessionHeader header = requireAccessibleHeader(reg.runtime(), sessionId, principal);
        SessionStore store = reg.runtime().sessionStore();
        List<SessionEntry> branch = store.getActiveBranch(sessionId);
        List<SessionEntry> allEntries = store.getAllEntries(sessionId);
        String leafId = store.currentLeafId(sessionId).orElse(null);

        return DevUiSessionInspector.inspect(
                reg.name(),
                reg.runtime(),
                reg.approvalBroker(),
                sessionId,
                header,
                branch,
                allEntries,
                leafId
        );
    }

    public boolean deleteSession(String agentName, String sessionId, Principal principal) {
        requireWritable("deleteSession");
        AgentRegistration reg = requireAgent(agentName);
        requireAccessibleHeader(reg.runtime(), sessionId, principal);
        return reg.runtime().sessionStore().delete(sessionId);
    }

    public Map<String, Object> rewind(String agentName, String sessionId, Principal principal, String entryId) {
        requireWritable("rewind");
        if (entryId == null || entryId.isBlank()) {
            throw new IllegalArgumentException("Field 'entryId' is required");
        }
        AgentRegistration reg = requireAgent(agentName);
        requireAccessibleHeader(reg.runtime(), sessionId, principal);
        Principal effective = principal != null ? principal : Principal.anonymous();
        AgentSession session = reg.runtime().openSession(sessionId, effective);
        session.rewindTo(entryId.trim());
        return Map.of("rewound", true, "sessionId", sessionId, "leafId", entryId.trim());
    }

    public DevUiDtos.SessionSummaryDto fork(
            String agentName,
            String sessionId,
            Principal principal,
            String fromEntryId,
            String title
    ) {
        requireWritable("fork");
        if (fromEntryId == null || fromEntryId.isBlank()) {
            throw new IllegalArgumentException("Field 'fromEntryId' is required");
        }
        AgentRegistration reg = requireAgent(agentName);
        requireAccessibleHeader(reg.runtime(), sessionId, principal);
        Principal effective = principal != null ? principal : Principal.anonymous();
        AgentSession source = reg.runtime().openSession(sessionId, effective);
        String newSessionId = "fork-" + UUID.randomUUID().toString().substring(0, 8);
        AgentSession forked = source.fork(fromEntryId.trim(), newSessionId);

        if (title != null && !title.isBlank()) {
            reg.runtime().sessionStore().appendToLeaf(forked.sessionId(), parentId -> new SessionEntry.SessionInfoEntry(
                    UUID.randomUUID().toString(),
                    parentId,
                    Instant.now(),
                    title.trim(),
                    Map.of()
            ));
        }
        SessionHeader forkedHeader = reg.runtime().sessionStore().getHeader(forked.sessionId())
                .orElse(SessionHeader.defaults(forked.sessionId()));
        List<SessionEntry> forkedBranch = reg.runtime().sessionStore().getActiveBranch(forked.sessionId());
        String effectiveTitle = (title != null && !title.isBlank()) ? title.trim() : forked.sessionId();
        return new DevUiDtos.SessionSummaryDto(
                forked.sessionId(),
                effectiveTitle,
                forkedHeader.tenantId(),
                forkedHeader.principalId(),
                forkedHeader.createdAt(),
                Instant.now(),
                forkedBranch.size(),
                forkedHeader.parentSessionId(),
                forkedHeader.parentEntryId()
        );
    }

    public Map<String, Object> compact(String agentName, String sessionId, Principal principal) {
        requireWritable("compact");
        AgentRegistration reg = requireAgent(agentName);
        requireAccessibleHeader(reg.runtime(), sessionId, principal);
        Principal effective = principal != null ? principal : Principal.anonymous();
        AgentSession session = reg.runtime().openSession(sessionId, effective);
        boolean compacted = session.compactNow();
        return Map.of("compacted", compacted, "sessionId", sessionId);
    }

    public DevUiDtos.ExportPayload exportEvalSet(String agentName, String sessionId, Principal principal) {
        AgentRegistration reg = requireAgent(agentName);
        requireAccessibleHeader(reg.runtime(), sessionId, principal);
        List<SessionEntry> branch = reg.runtime().sessionStore().getActiveBranch(sessionId);
        String modelId = reg.runtime().modelSpec() != null ? reg.runtime().modelSpec().id() : "unknown-model";
        return evalExportBridge.exportEvalSet(reg.name(), sessionId, modelId, branch);
    }

    public DevUiDtos.ExportPayload exportCassette(String agentName, String sessionId, Principal principal) {
        AgentRegistration reg = requireAgent(agentName);
        requireAccessibleHeader(reg.runtime(), sessionId, principal);
        List<SessionEntry> branch = reg.runtime().sessionStore().getActiveBranch(sessionId);
        String modelId = reg.runtime().modelSpec() != null ? reg.runtime().modelSpec().id() : "unknown-model";
        return evalExportBridge.exportCassette(sessionId, modelId, branch);
    }

    private static SessionHeader requireAccessibleHeader(AgentRuntime runtime, String sessionId, Principal principal) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId must not be blank");
        }
        Optional<SessionHeader> headerOpt = runtime.sessionStore().getHeader(sessionId);
        if (headerOpt.isEmpty()) {
            throw new DevUiExceptions.DevUiNotFoundException("Session '" + sessionId + "' not found");
        }
        Principal effective = principal != null ? principal : Principal.anonymous();
        if (!runtime.sessionAccessPolicy().permits(headerOpt.get(), effective)) {
            throw new SessionAccessDeniedException(sessionId, runtime.sessionAccessPolicy());
        }
        return headerOpt.get();
    }
}
