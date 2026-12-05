package dev.openhusky.sandbox.remote;

import dev.openhusky.sandbox.SandboxException;
import dev.openhusky.sandbox.SandboxPaths;
import dev.openhusky.session.JsonlSessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionHeader;
import dev.openhusky.session.SessionProjection;
import dev.openhusky.session.SessionProjector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Vendor-neutral contract tests for the Tier L4 remote sandbox SPI ({@link SandboxHandle},
 * {@link RemoteSandboxSpec}, and {@link SandboxPaths} remote POSIX confinement helpers).
 */
class RemoteSandboxSpiTest {

    @Test
    void sandboxHandleJsonAndStatePatchRoundTrip(@TempDir Path tempDir) {
        Instant expiresAt = Instant.parse("2030-06-15T12:30:00Z");
        SandboxHandle original = new SandboxHandle(
                "cloud-vm",
                "sbx_12345",
                "/workspace/project/",
                "https://sandbox.example.internal",
                expiresAt,
                Map.of("tenant", "acme", "region", "us-east-1")
        );

        assertEquals("/workspace/project", original.workspaceRoot());
        assertEquals("cloud-vm", original.provider());
        assertEquals("sbx_12345", original.sandboxId());

        // Compact JSON round-trip
        String json = original.toJson();
        assertEquals(original, SandboxHandle.fromJson(json));

        // StatePatchEntry + SessionStore + SessionProjector round-trip
        JsonlSessionStore store = JsonlSessionStore.open(tempDir);
        String sessionId = "l4-spi-roundtrip";
        store.create(SessionHeader.defaults(sessionId));
        store.appendToLeaf(sessionId, parentId -> new SessionEntry.StatePatchEntry(
                "entry-1",
                parentId,
                Instant.now(),
                "sandbox",
                Map.of(SandboxHandle.DEFAULT_STATE_KEY, original.toStateMap())
        ));

        SessionProjection projection = SessionProjector.project(store.getActiveBranch(sessionId));
        @SuppressWarnings("unchecked")
        Map<String, Object> stateMap = (Map<String, Object>) projection.state()
                .get("sandbox")
                .get(SandboxHandle.DEFAULT_STATE_KEY);
        assertEquals(original, SandboxHandle.fromStateMap(stateMap));

        // Minimal handle with optional fields omitted
        SandboxHandle minimal = new SandboxHandle("custom", "id-1", "/", null, null, null);
        assertEquals("/", minimal.workspaceRoot());
        assertNull(minimal.endpointUrl());
        assertNull(minimal.expiresAt());
        assertTrue(minimal.metadata().isEmpty());
        assertEquals(minimal, SandboxHandle.fromJson(minimal.toJson()));
        assertEquals(minimal, SandboxHandle.fromStateMap(minimal.toStateMap()));
    }

    @Test
    void sandboxHandleValidation() {
        assertThrows(IllegalArgumentException.class,
                () -> new SandboxHandle(" ", "id-1", "/workspace", null, null, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new SandboxHandle("cloud", "", "/workspace", null, null, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new SandboxHandle("cloud", "id-1", "   ", null, null, Map.of()));
        assertThrows(SandboxException.class,
                () -> new SandboxHandle("cloud", "id-1", "relative/dir", null, null, Map.of()));
        assertThrows(SandboxException.class,
                () -> new SandboxHandle("cloud", "id-1", "/workspace/../etc", null, null, Map.of()));

        Map<String, String> nullValMeta = new LinkedHashMap<>();
        nullValMeta.put("k", null);
        assertThrows(NullPointerException.class,
                () -> new SandboxHandle("cloud", "id-1", "/workspace", null, null, nullValMeta));

        assertThrows(IllegalArgumentException.class, () -> SandboxHandle.fromStateMap(null));
        assertThrows(IllegalArgumentException.class, () -> SandboxHandle.fromStateMap(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> SandboxHandle.fromJson("  "));
        assertThrows(IllegalArgumentException.class, () -> SandboxHandle.fromStateMap(Map.of(
                "provider", "cloud",
                "sandboxId", "id-1",
                "workspaceRoot", "/workspace",
                "expiresAt", "not-an-instant"
        )));
        assertThrows(IllegalArgumentException.class, () -> SandboxHandle.fromStateMap(Map.of(
                "provider", "cloud",
                "sandboxId", "id-1",
                "workspaceRoot", "/workspace",
                "metadata", "not-a-map"
        )));
    }

    @Test
    void remoteSandboxSpecBuilderAndValidation() {
        RemoteSandboxSpec defaults = RemoteSandboxSpec.defaults();
        assertNull(defaults.name());
        assertNull(defaults.image());
        assertNull(defaults.workspaceRoot());
        assertNull(defaults.vcpus());
        assertNull(defaults.memoryMb());
        assertNull(defaults.diskGb());
        assertNull(defaults.autoSuspendAfterSeconds());
        assertTrue(defaults.env().isEmpty());
        assertTrue(defaults.metadata().isEmpty());

        RemoteSandboxSpec spec = RemoteSandboxSpec.builder()
                .name("  agent-box  ")
                .image("  ubuntu-dev:24.04 ")
                .workspaceRoot("/data/home/./ws/")
                .vcpus(4)
                .memoryMb(8192)
                .diskGb(20)
                .autoSuspendAfterSeconds(0)
                .putEnv("ENV", "prod")
                .putMetadata("team", "platform")
                .build();

        assertEquals("agent-box", spec.name());
        assertEquals("ubuntu-dev:24.04", spec.image());
        assertEquals("/data/home/ws", spec.workspaceRoot());
        assertEquals(4, spec.vcpus());
        assertEquals(8192, spec.memoryMb());
        assertEquals(20, spec.diskGb());
        assertEquals(0, spec.autoSuspendAfterSeconds());
        assertEquals(Map.of("ENV", "prod"), spec.env());
        assertEquals(Map.of("team", "platform"), spec.metadata());
        assertThrows(UnsupportedOperationException.class, () -> spec.env().put("X", "1"));
        assertThrows(UnsupportedOperationException.class, () -> spec.metadata().put("X", "1"));

        assertThrows(IllegalArgumentException.class, () -> RemoteSandboxSpec.builder().vcpus(0).build());
        assertThrows(IllegalArgumentException.class, () -> RemoteSandboxSpec.builder().memoryMb(-512).build());
        assertThrows(IllegalArgumentException.class, () -> RemoteSandboxSpec.builder().diskGb(0).build());
        assertThrows(IllegalArgumentException.class,
                () -> RemoteSandboxSpec.builder().autoSuspendAfterSeconds(-1).build());
        assertThrows(SandboxException.class,
                () -> RemoteSandboxSpec.builder().workspaceRoot("relative/root").build());
        assertThrows(NullPointerException.class,
                () -> RemoteSandboxSpec.builder().putEnv("K", null));
        assertThrows(NullPointerException.class,
                () -> RemoteSandboxSpec.builder().putMetadata(null, "V"));
    }

    @Test
    void sandboxPathsRemotePosixConfinement() {
        // normalizePosixRoot
        assertEquals("/", SandboxPaths.normalizePosixRoot("/"));
        assertEquals("/", SandboxPaths.normalizePosixRoot("///./"));
        assertEquals("/data/home/ws", SandboxPaths.normalizePosixRoot("/data/home/./ws///"));
        assertThrows(SandboxException.class, () -> SandboxPaths.normalizePosixRoot(""));
        assertThrows(SandboxException.class, () -> SandboxPaths.normalizePosixRoot("data/home"));
        assertThrows(SandboxException.class, () -> SandboxPaths.normalizePosixRoot("/data/../etc"));
        assertThrows(SandboxException.class, () -> SandboxPaths.normalizePosixRoot("/data\\home"));
        assertThrows(SandboxException.class, () -> SandboxPaths.normalizePosixRoot("/data/\0home"));

        // resolveRemoteFilePath
        assertEquals("/workspace/src/App.java",
                SandboxPaths.resolveRemoteFilePath("/workspace/", "src/./App.java"));
        assertEquals("/app.txt", SandboxPaths.resolveRemoteFilePath("/", "app.txt"));
        assertThrows(SandboxException.class, () -> SandboxPaths.resolveRemoteFilePath("/workspace", "."));
        assertThrows(SandboxException.class, () -> SandboxPaths.resolveRemoteFilePath("/workspace", "../etc/passwd"));
        assertThrows(SandboxException.class, () -> SandboxPaths.resolveRemoteFilePath("/workspace", "/etc/passwd"));
        assertThrows(SandboxException.class, () -> SandboxPaths.resolveRemoteFilePath("/workspace", "a\\b.txt"));
        assertThrows(SandboxException.class, () -> SandboxPaths.resolveRemoteFilePath("/workspace", "a\0b.txt"));

        // resolveRemoteDirPath
        assertEquals("/workspace", SandboxPaths.resolveRemoteDirPath("/workspace/", "."));
        assertEquals("/workspace", SandboxPaths.resolveRemoteDirPath("/workspace", ""));
        assertEquals("/workspace/sub/dir", SandboxPaths.resolveRemoteDirPath("/workspace", "sub/dir/"));
        assertEquals("/sub", SandboxPaths.resolveRemoteDirPath("/", "sub"));
        assertThrows(SandboxException.class, () -> SandboxPaths.resolveRemoteDirPath("/workspace", "../outside"));
        assertThrows(SandboxException.class, () -> SandboxPaths.resolveRemoteDirPath("/workspace", "/etc"));

        // isConfinedPosixPath (including sibling prefix boundary check)
        assertTrue(SandboxPaths.isConfinedPosixPath("/data/home", "/data/home"));
        assertTrue(SandboxPaths.isConfinedPosixPath("/data/home", "/data/home/project/a.txt"));
        assertTrue(SandboxPaths.isConfinedPosixPath("/", "/etc/hosts"));
        assertFalse(SandboxPaths.isConfinedPosixPath("/data/home", "/data/home2/secret.txt"));
        assertFalse(SandboxPaths.isConfinedPosixPath("/data/home", "/etc/passwd"));
        assertFalse(SandboxPaths.isConfinedPosixPath("/data/home", "/data/home/../etc/passwd"));
        assertFalse(SandboxPaths.isConfinedPosixPath("/data/home", "relative/path"));
        assertFalse(SandboxPaths.isConfinedPosixPath("/data/home", null));
        assertFalse(SandboxPaths.isConfinedPosixPath("/data/home", "   "));
    }
}
