package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.devui.DevUiApiService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OpenHuskyDevUiMvcAutoConfigurationTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final WebApplicationContextRunner webContextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class,
                    OpenHuskyDevUiMvcAutoConfiguration.class
            ));

    @Test
    void disabledByDefaultWhenPropertyOmitted() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");

        webContextRunner
                .withBean(LlmProvider.class, () -> provider)
                .run(context -> {
                    assertThat(context).doesNotHaveBean(DevUiApiService.class);
                    assertThat(context).doesNotHaveBean(OpenHuskyDevUiMvcController.class);
                });
    }

    @Test
    void mountsMultiAgentStaticUiSseRunSuspendHitlRewindAndFailClosed501Export() {
        LlmProvider provider = (req, sig, onEvent) -> {
            Message last = req.messages().get(req.messages().size() - 1);
            if (last instanceof Message.ToolMessage tm) {
                String txt = "Done: " + tm.toolResults().get(0).plainText();
                onEvent.accept(new StreamEvent.TextDelta(txt));
                return new ChatResponse(Message.AssistantMessage.text(txt), StopReason.END_TURN, new TokenUsage(10, 5, 0, 0), req.model().id());
            }
            if (last instanceof Message.UserMessage um && um.plainText().contains("Transfer")) {
                ContentBlock.ToolCallBlock tc = new ContentBlock.ToolCallBlock("tc-1", "wire_transfer", "{\"amount\":100}");
                onEvent.accept(new StreamEvent.ToolCallEnd(0, tc));
                return new ChatResponse(
                        new Message.AssistantMessage(List.of(tc), StopReason.TOOL_USE, new TokenUsage(15, 5, 0, 0), Map.of()),
                        StopReason.TOOL_USE, new TokenUsage(15, 5, 0, 0), req.model().id());
            }
            String txt = "Reply from " + req.model().id();
            onEvent.accept(new StreamEvent.TextDelta(txt));
            return new ChatResponse(Message.AssistantMessage.text(txt), StopReason.END_TURN, new TokenUsage(8, 4, 0, 0), req.model().id());
        };

        webContextRunner
                .withBean("stubProv", LlmProvider.class, () -> provider)
                .withUserConfiguration(TransferToolConfig.class)
                .withPropertyValues(
                        "openhusky.devui.enabled=true",
                        "openhusky.devui.heartbeat-interval=0s",
                        "openhusky.cluster.approval-mode=suspend",
                        "openhusky.permissions.require-approval=wire_transfer",
                        "openhusky.models.fast.provider=stubProv",
                        "openhusky.models.fast.model=fast-v1",
                        "openhusky.models.smart.provider=stubProv",
                        "openhusky.models.smart.model=smart-v2",
                        "openhusky.default-agent=triage",
                        "openhusky.agents.triage.model=fast",
                        "openhusky.agents.triage.tools=wire_transfer",
                        "openhusky.agents.billing.model=smart"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(DevUiApiService.class);
                    assertThat(context).hasSingleBean(OpenHuskyDevUiMvcController.class);
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // 1. Bare path redirect (respecting contextPath!)
                    mvc.perform(get("/app/openhusky-ui").contextPath("/app"))
                            .andExpect(status().isFound())
                            .andExpect(header().string("Location", "/app/openhusky-ui/"));

                    mvc.perform(get("/openhusky-ui/"))
                            .andExpect(status().isOk());

                    // 2. Multi-agent /api/meta
                    mvc.perform(get("/openhusky-ui/api/meta"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.defaultAgent").value("triage"))
                            .andExpect(jsonPath("$.agents.length()").value(2))
                            .andExpect(jsonPath("$.capabilities.evalExport").value(false));

                    // 3. AG-UI SSE run triggering SUSPEND HITL
                    MvcResult asyncRun = mvc.perform(post("/openhusky-ui/api/agents/triage/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"spring-t1\",\"messages\":[{\"role\":\"user\",\"content\":\"Transfer 100\"}]}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    asyncRun.getAsyncResult(5000);
                    String sseBody = mvc.perform(asyncDispatch(asyncRun))
                            .andExpect(status().isOk())
                            .andReturn().getResponse().getContentAsString();
                    assertThat(sseBody).contains("openhusky:approval_requested");

                    // 4. Inspect session detail & approve with modifiedArguments
                    String detailJson = mvc.perform(get("/openhusky-ui/api/agents/triage/sessions/spring-t1"))
                            .andExpect(status().isOk())
                            .andReturn().getResponse().getContentAsString();
                    JsonNode detail = MAPPER.readTree(detailJson);
                    String approvalId = detail.get("pendingApprovals").get(0).get("approvalId").asText();
                    String firstEntryId = detail.get("branchTree").get(0).get("id").asText();

                    MvcResult approveAsync = mvc.perform(post(
                                    "/openhusky-ui/api/agents/triage/sessions/spring-t1/approvals/" + approvalId)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .accept(MediaType.APPLICATION_JSON)
                                    .content("{\"decision\":\"APPROVE_ONCE\",\"modifiedArguments\":{\"amount\":42}}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    approveAsync.getAsyncResult(5000);
                    mvc.perform(asyncDispatch(approveAsync))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.resolved").value(true))
                            .andExpect(jsonPath("$.finalText").value(org.hamcrest.Matchers.containsString("Transfer ok: 42")));

                    // 5. Rewind works; Export returns 501 because openhusky-eval is absent from starter classpath
                    mvc.perform(post("/openhusky-ui/api/agents/triage/sessions/spring-t1/rewind")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"entryId\":\"" + firstEntryId + "\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.rewound").value(true));

                    mvc.perform(get("/openhusky-ui/api/agents/triage/sessions/spring-t1/export/evalset"))
                            .andExpect(status().isNotImplemented());
                });
    }

    @Test
    void failClosedSecurityMatrixForLoopbackProxyHeadersRemoteStartupAndReadOnly() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");

        // 1. Default allow-remote=false rejects non-loopback remoteAddr and X-Forwarded-For with 403
        webContextRunner
                .withBean(LlmProvider.class, () -> provider)
                .withPropertyValues("openhusky.devui.enabled=true", "openhusky.devui.read-only=true")
                .run(context -> {
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // Non-loopback IP -> 403
                    mvc.perform(get("/openhusky-ui/api/meta")
                                    .with(req -> { req.setRemoteAddr("10.0.0.5"); return req; }))
                            .andExpect(status().isForbidden());

                    // Loopback IP + X-Forwarded-For -> 403
                    mvc.perform(get("/openhusky-ui/api/meta")
                                    .header("X-Forwarded-For", "203.0.113.9"))
                            .andExpect(status().isForbidden());

                    // Direct loopback -> 200 on GET, 403 on read-only mutation
                    mvc.perform(get("/openhusky-ui/api/meta"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.readOnly").value(true));

                    mvc.perform(post("/openhusky-ui/api/agents/default/sessions")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{}"))
                            .andExpect(status().isForbidden());
                });

        // 2. allow-remote=true without principal resolver fails startup
        webContextRunner
                .withBean(LlmProvider.class, () -> provider)
                .withPropertyValues("openhusky.devui.enabled=true", "openhusky.devui.allow-remote=true")
                .run(context -> assertThat(context).hasFailed());

        // 3. allow-remote=true + SpringDevUiPrincipalResolver enforces auth (401 without token, 200 with token)
        SpringDevUiPrincipalResolver tokenAuth = req -> {
            if ("Bearer secret".equals(req.getHeader("Authorization"))) {
                return Principal.of("dev-admin");
            }
            throw AgUiAuthException.unauthorized("Missing token");
        };
        webContextRunner
                .withBean(LlmProvider.class, () -> provider)
                .withBean(SpringDevUiPrincipalResolver.class, () -> tokenAuth)
                .withPropertyValues("openhusky.devui.enabled=true", "openhusky.devui.allow-remote=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

                    mvc.perform(get("/openhusky-ui/api/meta")
                                    .with(req -> { req.setRemoteAddr("10.0.0.5"); return req; }))
                            .andExpect(status().isUnauthorized());

                    mvc.perform(get("/openhusky-ui/api/meta")
                                    .header("Authorization", "Bearer secret")
                                    .with(req -> { req.setRemoteAddr("10.0.0.5"); return req; }))
                            .andExpect(status().isOk());
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class TransferToolConfig {
        @Bean
        TransferToolBean transferToolBean() {
            return new TransferToolBean();
        }
    }

    @OpenHuskyTools
    static class TransferToolBean {
        @Tool(name = "wire_transfer", description = "Transfers funds")
        public String wireTransfer(@ToolParam(name = "amount") int amount) {
            return "Transfer ok: " + amount;
        }
    }
}
