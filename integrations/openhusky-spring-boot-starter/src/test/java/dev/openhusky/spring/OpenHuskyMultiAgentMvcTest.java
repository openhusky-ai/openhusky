package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.a2a.codec.A2aJsonRpcCodec;
import dev.openhusky.a2a.server.A2aAuthException;
import dev.openhusky.agui.AgUiAuthException;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.tool.Principal;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class OpenHuskyMultiAgentMvcTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final WebApplicationContextRunner webContextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class,
                    OpenHuskyAgUiMvcAutoConfiguration.class,
                    OpenHuskyA2aAutoConfiguration.class,
                    OpenHuskyA2aMvcAutoConfiguration.class
            ));

    @Test
    void multiPathAgUiAndA2aRoutePerAgentAndEnforce401Before404() throws Exception {
        LlmProvider provider = (req, sig, onEvent) -> {
            String sys = req.systemPrompt() != null ? req.systemPrompt() : "";
            String tag = sys.contains("ShopSys") ? "from-shop" : "from-support";
            String reply = tag + ":" + req.model().id();
            onEvent.accept(new StreamEvent.TextDelta(reply));
            return new ChatResponse(
                    Message.AssistantMessage.text(reply),
                    StopReason.END_TURN,
                    new TokenUsage(4, 2, 0, 0),
                    req.model().id()
            );
        };

        SpringAgUiPrincipalResolver agUiAuth = req -> {
            if ("Bearer ok".equals(req.getHeader("Authorization"))) {
                return Principal.of("alice");
            }
            throw AgUiAuthException.unauthorized("Missing agui token");
        };
        SpringA2aPrincipalResolver a2aAuth = req -> {
            if ("Bearer ok".equals(req.getHeader("Authorization"))) {
                return Principal.of("alice");
            }
            throw A2aAuthException.unauthorized("Missing a2a token");
        };

        webContextRunner
                .withBean("stubProv", LlmProvider.class, () -> provider)
                .withBean(SpringAgUiPrincipalResolver.class, () -> agUiAuth)
                .withBean(SpringA2aPrincipalResolver.class, () -> a2aAuth)
                .withPropertyValues(
                        "openhusky.models.fast.provider=stubProv",
                        "openhusky.models.fast.model=fast-v1",
                        "openhusky.models.smart.provider=stubProv",
                        "openhusky.models.smart.model=smart-v2",
                        "openhusky.default-agent=shop",
                        "openhusky.agents.shop.model=fast",
                        "openhusky.agents.shop.system-prompt=ShopSys",
                        "openhusky.agents.shop.a2a.description=Shop Specialist",
                        "openhusky.agents.support.model=smart",
                        "openhusky.agents.support.system-prompt=SupportSys",
                        "openhusky.agents.support.a2a.description=Support Specialist",
                        "openhusky.a2a.public-agent-card=true"
                )
                .run(context -> {
                    assertThat(context.getStartupFailure()).isNull();
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // 1. AG-UI 401 BEFORE 404 on unknown agent when unauthenticated
                    mockMvc.perform(post("/agui/unknown/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                            .andExpect(status().isUnauthorized());

                    // 2. AG-UI authenticated unknown agent returns 404
                    mockMvc.perform(post("/agui/unknown/run")
                                    .header("Authorization", "Bearer ok")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                            .andExpect(status().isNotFound());

                    // 3. AG-UI /agui/support/run routes to support runtime
                    MvcResult supportAsync = mockMvc.perform(post("/agui/support/run")
                                    .header("Authorization", "Bearer ok")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-sup\",\"messages\":[{\"role\":\"user\",\"content\":\"help\"}]}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    MvcResult supportDone = mockMvc.perform(asyncDispatch(supportAsync))
                            .andExpect(status().isOk())
                            .andReturn();
                    assertThat(supportDone.getResponse().getContentAsString()).contains("from-support:smart-v2");

                    // 4. AG-UI /agui/run routes to default (shop)
                    MvcResult defaultAsync = mockMvc.perform(post("/agui/run")
                                    .header("Authorization", "Bearer ok")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t-def\",\"messages\":[{\"role\":\"user\",\"content\":\"buy\"}]}"))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    MvcResult defaultDone = mockMvc.perform(asyncDispatch(defaultAsync))
                            .andExpect(status().isOk())
                            .andReturn();
                    assertThat(defaultDone.getResponse().getContentAsString()).contains("from-shop:fast-v1");

                    // 5. A2A AgentCard per agent & default
                    mockMvc.perform(get("/a2a/shop/.well-known/agent-card.json"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.name").value("shop"))
                            .andExpect(jsonPath("$.description").value("Shop Specialist"))
                            .andExpect(jsonPath("$.url").value("http://localhost/a2a/shop"));

                    mockMvc.perform(get("/a2a/support/.well-known/agent.json"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.name").value("support"))
                            .andExpect(jsonPath("$.description").value("Support Specialist"))
                            .andExpect(jsonPath("$.url").value("http://localhost/a2a/support"));

                    mockMvc.perform(get("/.well-known/agent-card.json"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.name").value("shop"));

                    // 6. A2A 401 BEFORE 404 on unknown agent when unauthenticated
                    String sendRpc = A2aJsonRpcCodec.toJson(java.util.Map.of(
                            "jsonrpc", "2.0",
                            "id", "req-1",
                            "method", "message/send",
                            "params", java.util.Map.of(
                                    "message", java.util.Map.of(
                                            "role", "user",
                                            "parts", java.util.List.of(java.util.Map.of("kind", "text", "text", "hi"))
                                    )
                            )
                    ));
                    mockMvc.perform(post("/a2a/unknown")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(sendRpc))
                            .andExpect(status().isUnauthorized());

                    // 7. A2A authenticated unknown agent returns 404
                    mockMvc.perform(post("/a2a/unknown")
                                    .header("Authorization", "Bearer ok")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(sendRpc))
                            .andExpect(status().isNotFound());

                    // 8. A2A POST /a2a/support executes support runtime
                    MvcResult a2aAsync = mockMvc.perform(post("/a2a/support")
                                    .header("Authorization", "Bearer ok")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(sendRpc))
                            .andExpect(request().asyncStarted())
                            .andReturn();
                    MvcResult a2aDone = mockMvc.perform(asyncDispatch(a2aAsync))
                            .andExpect(status().isOk())
                            .andReturn();
                    JsonNode rpcResp = MAPPER.readTree(a2aDone.getResponse().getContentAsString());
                    assertThat(rpcResp.toString()).contains("from-support:smart-v2");
                });
    }

    @Test
    void multiAgentWithoutDefaultReturns404OnDefaultPathsButRoutesNamedPaths() throws Exception {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok:" + req.model().id()),
                StopReason.END_TURN,
                TokenUsage.ZERO,
                req.model().id()
        );

        webContextRunner
                .withBean("stubProv", LlmProvider.class, () -> provider)
                .withPropertyValues(
                        "openhusky.models.m1.provider=stubProv",
                        "openhusky.models.m1.model=model-a",
                        "openhusky.models.m2.provider=stubProv",
                        "openhusky.models.m2.model=model-b",
                        "openhusky.agents.alpha.model=m1",
                        "openhusky.agents.beta.model=m2",
                        "openhusky.agui.mvc.allow-anonymous=true",
                        "openhusky.a2a.allow-anonymous=true",
                        "openhusky.a2a.public-agent-card=false"
                )
                .run(context -> {
                    assertThat(context.getStartupFailure()).isNull();
                    MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

                    mockMvc.perform(post("/agui/run")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"threadId\":\"t1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"))
                            .andExpect(status().isNotFound());

                    mockMvc.perform(get("/.well-known/agent-card.json"))
                            .andExpect(status().isNotFound());

                    mockMvc.perform(post("/a2a")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{}"))
                            .andExpect(status().isNotFound());

                    mockMvc.perform(get("/a2a/beta/.well-known/agent-card.json"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.name").value("beta"));
                });
    }
}
