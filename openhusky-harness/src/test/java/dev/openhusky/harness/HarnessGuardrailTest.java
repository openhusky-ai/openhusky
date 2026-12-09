package dev.openhusky.harness;

import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.core.guardrail.InputGuardrail;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HarnessGuardrailTest {

    private static final ModelSpec MODEL = ModelSpec.custom("mock-harness", 32_000, 4_096);

    @Test
    void eventRecorderRecordsNoticesForGuardrailBlockedAndQuotaExceeded(@TempDir Path tempDir) {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                new Message.AssistantMessage(List.of(new ContentBlock.TextBlock("ok")),
                        StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), Map.of()),
                StopReason.END_TURN, new TokenUsage(5, 5, 0, 0), MODEL.id());

        InMemorySessionStore store = new InMemorySessionStore();
        HarnessConfig config = HarnessConfig.builder()
                .workspaceDir(tempDir.resolve("workspace"))
                .dbPath(tempDir.resolve("studio.db"))
                .build();
        HarnessModelRegistry registry = HarnessModelRegistry.fromEnvironment(Map.of());
        HarnessProfiles profiles = HarnessProfiles.create(config, registry, store, new AgUiApprovalBroker());
        HarnessSessionEventRecorder recorder = new HarnessSessionEventRecorder(store, profiles);
        try {
            // 1. GUARDRAIL_BLOCKED notice
            AgentRuntime rt1 = AgentRuntime.builder()
                    .sessionStore(store)
                    .provider(provider)
                    .model(MODEL)
                    .inputGuardrail(ctx -> InputGuardrail.Result.block("BLK", "blocked", "Refused"))
                    .build();
            try {
                AgentSession s1 = rt1.openSession("harness-g", Principal.anonymous());
                HarnessSessionManager.ManagedSession m1 = new HarnessSessionManager.ManagedSession(
                        "harness-g", HarnessProfiles.CODING_OPS, s1, MODEL.id(),
                        ReasoningEffort.NONE, HarnessPermissionMode.READ_ONLY);
                recorder.subscribe(m1);
                s1.prompt("bad");
                List<SessionEntry> branch = store.getActiveBranch("harness-g");
                assertTrue(branch.stream().anyMatch(e -> e instanceof SessionEntry.CustomEntry ce
                        && HarnessSessionManager.CUSTOM_RUN_ERROR_TYPE.equals(ce.type())
                        && String.valueOf(ce.payload().get("message")).contains("guardrail")));
            } finally {
                rt1.close();
            }

            // 2. QUOTA_EXCEEDED notice
            AgentRuntime rt2 = AgentRuntime.builder()
                    .sessionStore(store)
                    .provider(provider)
                    .model(MODEL)
                    .quotaPolicy(new QuotaPolicy() {
                        @Override public QuotaLease acquireRun(RunQuotaRequest req) {
                            return QuotaPolicy.unlimited().acquireRun(req);
                        }
                        @Override public StepQuotaDecision checkBeforeStep(QuotaLease lease, StepQuotaRequest req) {
                            return StepQuotaDecision.deny("RPM", "over", Duration.ofSeconds(5));
                        }
                    })
                    .build();
            try {
                AgentSession s2 = rt2.openSession("harness-q", Principal.anonymous());
                HarnessSessionManager.ManagedSession m2 = new HarnessSessionManager.ManagedSession(
                        "harness-q", HarnessProfiles.CODING_OPS, s2, MODEL.id(),
                        ReasoningEffort.NONE, HarnessPermissionMode.READ_ONLY);
                recorder.subscribe(m2);
                s2.prompt("hi");
                List<SessionEntry> branch = store.getActiveBranch("harness-q");
                assertTrue(branch.stream().anyMatch(e -> e instanceof SessionEntry.CustomEntry ce
                        && HarnessSessionManager.CUSTOM_RUN_ERROR_TYPE.equals(ce.type())
                        && String.valueOf(ce.payload().get("message")).contains("quota")));
            } finally {
                rt2.close();
            }
        } finally {
            profiles.close();
        }
    }
}
