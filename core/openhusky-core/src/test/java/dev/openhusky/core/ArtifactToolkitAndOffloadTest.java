package dev.openhusky.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.core.artifact.ArtifactMetadata;
import dev.openhusky.core.artifact.ArtifactPutRequest;
import dev.openhusky.core.artifact.ArtifactScope;
import dev.openhusky.core.artifact.ArtifactStore;
import dev.openhusky.core.artifact.ArtifactToolkit;
import dev.openhusky.core.artifact.InMemoryArtifactStore;
import dev.openhusky.core.artifact.LocalFileArtifactStore;
import dev.openhusky.core.interceptor.OutputOffloadToolInterceptor;
import dev.openhusky.core.interceptor.ToolInterceptor;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolExecutionMode;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ArtifactToolkitAndOffloadTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void outputOffloadSpillsToArtifactStoreAndReadListRoundtripWithoutHostPathLeak(@TempDir Path tempDir) {
        LocalFileArtifactStore store = LocalFileArtifactStore.builder(tempDir)
                .maxObjectBytes(1024 * 1024)
                .build();
        OutputOffloadToolInterceptor offload = OutputOffloadToolInterceptor.spillingTo(store, 256);

        String fullPayload = "START_" + "0123456789".repeat(80) + "_END";
        AgentTool hugeTool = simpleTool("dump_logs", ctx -> ToolResult.ok(List.of(
                new ContentBlock.TextBlock(fullPayload),
                ContentBlock.ImageBlock.fromUrl("https://example.com/img.png")
        )));

        ToolContext ctx = new ToolContext("sess-1", "run-1", "call-1",
                Principal.of("u1", "tenant-a"), AbortSignal.none(), null, Map.of());

        ToolResult res = offload.intercept(new ToolInterceptor.Invocation(hugeTool, ctx, Map.of()),
                inv -> inv.tool().execute(inv.context(), inv.arguments()));

        assertTrue(res.plainText().startsWith("START_"));
        assertTrue(res.plainText().endsWith("_END"));
        assertTrue(res.plainText().contains("read_artifact("));
        assertFalse(res.plainText().contains(tempDir.toString()));
        assertFalse(res.details().containsKey("offloadPath"));
        assertEquals(true, res.details().get("truncated"));
        assertEquals(fullPayload.length(), res.details().get("originalChars"));

        String artifactId = (String) res.details().get("artifactId");
        assertNotNull(artifactId);
        assertTrue(artifactId.startsWith("art_"));

        // Retry with same idempotencyKey reuses exact same artifact
        ToolResult retryRes = offload.intercept(new ToolInterceptor.Invocation(hugeTool, ctx, Map.of()),
                inv -> inv.tool().execute(inv.context(), inv.arguments()));
        assertEquals(artifactId, retryRes.details().get("artifactId"));

        // Toolkit tools are PARALLEL_SAFE and readOnly=true
        List<AgentTool> tools = ArtifactToolkit.tools(store);
        AgentTool readTool = tools.stream().filter(t -> "read_artifact".equals(t.spec().name())).findFirst().orElseThrow();
        AgentTool listTool = tools.stream().filter(t -> "list_artifacts".equals(t.spec().name())).findFirst().orElseThrow();
        assertEquals(ToolExecutionMode.PARALLEL_SAFE, readTool.executionMode());
        assertEquals(ToolExecutionMode.PARALLEL_SAFE, listTool.executionMode());
        assertTrue(readTool.readOnly());
        assertTrue(listTool.readOnly());

        // List artifacts in session
        ToolResult listRes = listTool.execute(ctx, Map.of());
        assertFalse(listRes.isError());
        assertEquals(1, listRes.details().get("count"));
        assertTrue(listRes.plainText().contains(artifactId));

        // Paginate full content via read_artifact and verify anti-recursion guard
        StringBuilder reconstructed = new StringBuilder();
        int offset = 0;
        while (true) {
            ToolResult page = offload.intercept(
                    new ToolInterceptor.Invocation(readTool, ctx, Map.of(
                            "artifact_id", artifactId,
                            "offset", offset,
                            "max_chars", 300
                    )),
                    inv -> inv.tool().execute(inv.context(), inv.arguments()));
            assertFalse(page.isError());
            // Anti-recursion: read_artifact page > 256 chars is NOT truncated/offloaded!
            assertNull(page.details().get("truncated"));
            String pageText = page.plainText();
            int headerEnd = pageText.indexOf('\n');
            int footerStart = pageText.lastIndexOf("\n[has_more=");
            reconstructed.append(pageText, headerEnd + 1, footerStart);
            if (!Boolean.TRUE.equals(page.details().get("hasMore"))) {
                break;
            }
            offset = (Integer) page.details().get("nextCharOffset");
        }
        assertEquals(fullPayload, reconstructed.toString());
    }

    @Test
    void outputOffloadDegradesGracefullyWhenArtifactTooLarge() {
        ArtifactStore tinyStore = InMemoryArtifactStore.builder()
                .maxObjectBytes(100)
                .build();
        OutputOffloadToolInterceptor offload = OutputOffloadToolInterceptor.spillingTo(tinyStore, 256);

        AgentTool hugeTool = simpleTool("dump", ctx -> ToolResult.ok("x".repeat(500)));
        ToolContext ctx = new ToolContext("s1", "r1", "c1", Principal.anonymous(), AbortSignal.none(), null, Map.of());

        ToolResult res = offload.intercept(new ToolInterceptor.Invocation(hugeTool, ctx, Map.of()),
                inv -> inv.tool().execute(inv.context(), inv.arguments()));
        assertFalse(res.isError());
        assertEquals(true, res.details().get("truncated"));
        assertEquals("TOO_LARGE", res.details().get("artifactOffloadSkipped"));
        assertTrue(res.plainText().contains("exceeded artifact store limit"));
    }

    @Test
    void artifactToolkitEnforcesScopeFlagsInBothListAndReadAndGuardsBinaryMime() {
        InMemoryArtifactStore store = InMemoryArtifactStore.create();
        Principal p = Principal.of("u1", "t1");
        ArtifactMetadata userArt = store.putText(
                ArtifactPutRequest.builder(ArtifactScope.forUser(p), "user-note.txt").build(), "user-data");
        ArtifactMetadata tenantArt = store.putText(
                ArtifactPutRequest.builder(ArtifactScope.forTenant(p), "tenant-note.txt").build(), "tenant-data");
        ArtifactMetadata pngArt = store.putBytes(
                ArtifactPutRequest.builder(ArtifactScope.forSession(p, "s1"), "chart.png")
                        .contentType("image/png").build(),
                new byte[]{1, 2, 3, 4});
        ArtifactMetadata vendorJsonArt = store.putText(
                ArtifactPutRequest.builder(ArtifactScope.forSession(p, "s1"), "doc.json")
                        .contentType("application/vnd.acme+json").build(),
                "{\"ok\":true}");

        List<AgentTool> restrictedTools = ArtifactToolkit.builder(store)
                .allowUserScope(false)
                .allowTenantScope(false)
                .build()
                .tools();
        AgentTool readTool = restrictedTools.stream().filter(t -> "read_artifact".equals(t.spec().name())).findFirst().orElseThrow();
        AgentTool listTool = restrictedTools.stream().filter(t -> "list_artifacts".equals(t.spec().name())).findFirst().orElseThrow();

        ToolContext ctx = new ToolContext("s1", "r1", "c1", p, AbortSignal.none(), null, Map.of());

        // list_artifacts rejects user & tenant when disabled
        assertTrue(listTool.execute(ctx, Map.of("scope", "user")).isError());
        assertTrue(listTool.execute(ctx, Map.of("scope", "tenant")).isError());

        // read_artifact ALSO rejects user & tenant when disabled with zero oracle leak
        ToolResult userReadDenied = readTool.execute(ctx, Map.of("artifact_id", userArt.id()));
        ToolResult tenantReadDenied = readTool.execute(ctx, Map.of("artifact_id", tenantArt.id()));
        ToolResult missingRead = readTool.execute(ctx, Map.of("artifact_id", "art_nonexistent"));
        assertTrue(userReadDenied.isError());
        assertTrue(tenantReadDenied.isError());
        assertEquals(missingRead.plainText().replace("art_nonexistent", userArt.id()), userReadDenied.plainText());
        assertEquals(missingRead.plainText().replace("art_nonexistent", tenantArt.id()), tenantReadDenied.plainText());

        // Binary MIME guard rejects image/png, allows +json
        ToolResult pngErr = readTool.execute(ctx, Map.of("artifact_id", pngArt.id()));
        assertTrue(pngErr.isError());
        assertTrue(pngErr.plainText().contains("binary content type"));

        ToolResult jsonOk = readTool.execute(ctx, Map.of("artifact_id", vendorJsonArt.id()));
        assertFalse(jsonOk.isError());
        assertTrue(jsonOk.plainText().contains("{\"ok\":true}"));
    }

    private static AgentTool simpleTool(String name, java.util.function.Function<ToolContext, ToolResult> fn) {
        return new AgentTool() {
            private final ToolSpec spec = new ToolSpec(name, name, MAPPER.createObjectNode().put("type", "object"));
            @Override public ToolSpec spec() { return spec; }
            @Override public ToolResult execute(ToolContext context, Map<String, Object> arguments) { return fn.apply(context); }
        };
    }
}
