package dev.openhusky.spring;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.cluster.jdbc.JdbcArtifactStore;
import dev.openhusky.cluster.jdbc.JdbcMemoryStore;
import dev.openhusky.core.artifact.ArtifactStore;
import dev.openhusky.core.artifact.InMemoryArtifactStore;
import dev.openhusky.core.artifact.LocalFileArtifactStore;
import dev.openhusky.core.knowledge.KnowledgeChunk;
import dev.openhusky.core.knowledge.KnowledgeRetriever;
import dev.openhusky.core.memory.InMemoryMemoryStore;
import dev.openhusky.core.memory.MemoryExtractor;
import dev.openhusky.core.memory.MemoryPutRequest;
import dev.openhusky.core.memory.MemoryScope;
import dev.openhusky.core.memory.MemoryStore;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolResult;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class OpenHuskyArtifactMemoryKnowledgeAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskyJdbcSessionAutoConfiguration.class,
                    OpenHuskyClusterAutoConfiguration.class,
                    OpenHuskyJdbcArtifactMemoryAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class
            ));

    private static DataSource newH2DataSource(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static LlmProvider echoProvider() {
        return (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"),
                StopReason.END_TURN,
                new TokenUsage(5, 5, 0, 0),
                "gpt-4.1"
        );
    }

    @Test
    void defaultStoreNoneDoesNotActivateArtifactOrMemoryBeansEvenUnderJdbcClusterMode() {
        DataSource ds = newH2DataSource("none_default");
        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=openai",
                        "openhusky.provider.model=gpt-4.1",
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=false"
                )
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, OpenHuskyArtifactMemoryKnowledgeAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(ArtifactStore.class);
                    assertThat(context).doesNotHaveBean(MemoryStore.class);
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.tools()).doesNotContainKeys("read_artifact", "list_artifacts",
                            "memory_remember", "memory_recall", "memory_forget", "search_knowledge");
                });
    }

    @Test
    void artifactMemoryAndKnowledgeWireEndToEndInSingleAndMultiAgentModes(@TempDir Path tempDir) throws Exception {
        // 1. LocalFileArtifactStore + custom offload + KnowledgeRetriever in single-agent mode
        AtomicInteger step = new AtomicInteger();
        LlmProvider toolCallingProvider = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(new Message.AssistantMessage(
                        List.of(new ContentBlock.ToolCallBlock("c1", "huge_tool", "{}")),
                        StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()), StopReason.TOOL_USE, TokenUsage.ZERO, "gpt-4.1");
            }
            return new ChatResponse(Message.AssistantMessage.text("done"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");
        };

        KnowledgeRetriever retriever = req -> List.of(
                new KnowledgeChunk("k1", "Policy text", "https://docs.example.com", "Policy", 0.9, Map.of()));

        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=openai",
                        "openhusky.provider.model=gpt-4.1",
                        "openhusky.permissions.mode=allow-all",
                        "openhusky.artifact.store=local",
                        "openhusky.artifact.local-dir=" + tempDir,
                        "openhusky.artifact.max-inline-chars=256",
                        "openhusky.knowledge.tool-name=kb_search",
                        "openhusky.knowledge.allowed-filter-keys[0]=category"
                )
                .withBean(LlmProvider.class, () -> toolCallingProvider)
                .withBean(KnowledgeRetriever.class, () -> retriever)
                .withBean(AgentTool.class, () -> new AgentTool() {
                    private final dev.openhusky.ai.model.ToolSpec spec = new dev.openhusky.ai.model.ToolSpec(
                            "huge_tool", "huge",
                            dev.openhusky.ai.transport.ProviderConfig.sharedObjectMapper()
                                    .createObjectNode().put("type", "object"));
                    @Override public dev.openhusky.ai.model.ToolSpec spec() { return spec; }
                    @Override public ToolResult execute(dev.openhusky.core.tool.ToolContext ctx, Map<String, Object> args) {
                        return ToolResult.ok("x".repeat(600));
                    }
                })
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(ArtifactStore.class)).isInstanceOf(LocalFileArtifactStore.class);
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.tools()).containsKeys("read_artifact", "list_artifacts", "kb_search");

                    Principal p = Principal.of("u1", "t1");
                    runtime.openSession("s-local-offload", p).prompt("run huge");
                    ArtifactStore store = context.getBean(ArtifactStore.class);
                    assertThat(store.list(dev.openhusky.core.artifact.ArtifactScope.forSession(p, "s-local-offload"),
                            dev.openhusky.core.artifact.ArtifactListQuery.defaults())).hasSize(1);
                });

        // 2. Multi-agent mode with memory.store=memory, per-agent MemoryToolkit, tools wildcard filtering, and AsyncMemoryIngestionListener
        CountDownLatch extractedLatch = new CountDownLatch(1);
        MemoryExtractor extractor = ctx -> {
            extractedLatch.countDown();
            return List.of(MemoryPutRequest.builder("auto.fact", "from-" + ctx.agentId()).build());
        };

        contextRunner
                .withPropertyValues(
                        "openhusky.models.fast.provider=echoStub",
                        "openhusky.models.fast.model=gpt-4.1",
                        "openhusky.default-model=fast",
                        "openhusky.agents.alpha.tools[0]=memory_*",
                        "openhusky.agents.beta.tools[0]=list_artifacts",
                        "openhusky.default-agent=alpha",
                        "openhusky.artifact.store=memory",
                        "openhusky.memory.store=memory",
                        "openhusky.memory.namespace=team",
                        "openhusky.memory.share-across-agents=false"
                )
                .withBean("echoStub", LlmProvider.class, OpenHuskyArtifactMemoryKnowledgeAutoConfigurationTest::echoProvider)
                .withBean(MemoryExtractor.class, () -> extractor)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(ArtifactStore.class)).isInstanceOf(InMemoryArtifactStore.class);
                    assertThat(context.getBean(MemoryStore.class)).isInstanceOf(InMemoryMemoryStore.class);

                    OpenHuskyAgentRegistry registry = context.getBean(OpenHuskyAgentRegistry.class);
                    AgentRuntime alpha = registry.require("alpha");
                    AgentRuntime beta = registry.require("beta");

                    // Wildcard filtering applied AFTER toolkit registration
                    assertThat(alpha.tools()).containsOnlyKeys("memory_remember", "memory_recall", "memory_forget");
                    assertThat(beta.tools()).containsOnlyKeys("list_artifacts");

                    Principal p = Principal.of("u-multi", "t-multi");
                    alpha.openSession("s-alpha", p).prompt("hi");
                    assertThat(extractedLatch.await(5, TimeUnit.SECONDS)).isTrue();

                    MemoryStore memStore = context.getBean(MemoryStore.class);
                    // Wait briefly for upsert after latch if needed
                    MemoryScope alphaScope = MemoryScope.forPrincipal(p, "alpha", "team");
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (memStore.getByKey(alphaScope, "auto.fact").isEmpty() && System.nanoTime() < deadline) {
                        Thread.sleep(10);
                    }
                    assertThat(memStore.getByKey(alphaScope, "auto.fact")).isPresent()
                            .get().satisfies(r -> assertThat(r.content()).isEqualTo("from-alpha"));
                });
    }

    @Test
    void jdbcArtifactAndMemoryAutoConfigAndFailFastGuards() {
        DataSource ds = newH2DataSource("jdbc_art_mem");
        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=openai",
                        "openhusky.provider.model=gpt-4.1",
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.table-prefix=oh_am_",
                        "openhusky.artifact.store=jdbc",
                        "openhusky.memory.store=jdbc"
                )
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, OpenHuskyArtifactMemoryKnowledgeAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(ArtifactStore.class)).isInstanceOf(JdbcArtifactStore.class);
                    assertThat(context.getBean(MemoryStore.class)).isInstanceOf(JdbcMemoryStore.class);
                });

        // Missing local-dir fails fast
        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=openai",
                        "openhusky.provider.model=gpt-4.1",
                        "openhusky.artifact.store=local"
                )
                .withBean(LlmProvider.class, OpenHuskyArtifactMemoryKnowledgeAutoConfigurationTest::echoProvider)
                .run(context -> assertThat(context).hasFailed());

        // Missing DataSource for jdbc fails fast
        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=openai",
                        "openhusky.provider.model=gpt-4.1",
                        "openhusky.memory.store=jdbc"
                )
                .withBean(LlmProvider.class, OpenHuskyArtifactMemoryKnowledgeAutoConfigurationTest::echoProvider)
                .run(context -> assertThat(context).hasFailed());
    }
}
