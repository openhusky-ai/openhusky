package dev.openhusky.cluster.redis;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Base64;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * Authoritative Redis key, hash-tag, bucket, and Pub/Sub channel schema (RFC-031 §2.3).
 *
 * <p>Guarantees:</p>
 * <ul>
 *   <li>Prefix {@code P} forbids braces ({@code {}} / {@code }}) so Cluster hash tags remain deterministic.</li>
 *   <li>All variable IDs use UTF-8 unpadded Base64URL encoding; empty/blank IDs are rejected.</li>
 *   <li>Tenant IDs normalize identically to RFC-022 ({@code null}/blank → {@code default}, else {@code trim()}).</li>
 *   <li>Streams are distributed across exactly 256 buckets: {@code B = CRC32(UTF8(runId)) % 256},
 *       colocating {@code meta}, {@code events}, and {@code active_index} in the same hash slot.</li>
 *   <li>Quota keys share hash tag {@code {tT}}, while {@code Pquota:ready} is a standalone marker key.</li>
 * </ul>
 */
public final class RedisKeySchema {

    public static final String DEFAULT_PREFIX = "openhusky:";
    public static final int STREAM_BUCKET_COUNT = 256;
    public static final String QUOTA_READY_VERSION = "1";

    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DECODER = Base64.getUrlDecoder();

    private final String prefix;

    public RedisKeySchema(String prefix) {
        this.prefix = validatePrefix(prefix);
    }

    public static RedisKeySchema defaults() {
        return new RedisKeySchema(DEFAULT_PREFIX);
    }

    public static String validatePrefix(String prefix) {
        String effective = (prefix == null || prefix.isBlank()) ? DEFAULT_PREFIX : prefix;
        if (effective.indexOf('{') >= 0 || effective.indexOf('}') >= 0) {
            throw new IllegalArgumentException("Redis keyPrefix must not contain '{' or '}': " + effective);
        }
        return effective;
    }

    public String prefix() {
        return prefix;
    }

    public static String encodeId(String id, String name) {
        if (id == null || id.isEmpty()) {
            throw new IllegalArgumentException(name + " must not be null or empty");
        }
        return B64_URL.encodeToString(id.getBytes(StandardCharsets.UTF_8));
    }

    public static String decodeId(String encoded) {
        Objects.requireNonNull(encoded, "encoded");
        return new String(B64_URL_DECODER.decode(encoded), StandardCharsets.UTF_8);
    }

    public static String normalizeTenantId(String tenantId) {
        return (tenantId == null || tenantId.isBlank()) ? "default" : tenantId.trim();
    }

    public static int streamBucket(String runId) {
        if (runId == null || runId.isEmpty()) {
            throw new IllegalArgumentException("runId must not be null or empty");
        }
        CRC32 crc = new CRC32();
        byte[] bytes = runId.getBytes(StandardCharsets.UTF_8);
        crc.update(bytes, 0, bytes.length);
        return (int) (crc.getValue() % STREAM_BUCKET_COUNT);
    }

    // --- Stream keys (co-located per bucket {bB}) ---

    public String streamMetaKey(String runId) {
        int b = streamBucket(runId);
        return prefix + "stream:{b" + b + "}:" + encodeId(runId, "runId") + ":meta";
    }

    public String streamEventsKey(String runId) {
        int b = streamBucket(runId);
        return prefix + "stream:{b" + b + "}:" + encodeId(runId, "runId") + ":events";
    }

    public String streamActiveIndexKey(int bucket) {
        validateBucket(bucket);
        return prefix + "stream:{b" + bucket + "}:active_index";
    }

    public String streamActiveIndexKeyForRun(String runId) {
        return streamActiveIndexKey(streamBucket(runId));
    }

    public String streamMetaKeyByEncoded(int bucket, String encodedRunId) {
        validateBucket(bucket);
        if (encodedRunId == null || encodedRunId.isEmpty()) {
            throw new IllegalArgumentException("encodedRunId must not be empty");
        }
        return prefix + "stream:{b" + bucket + "}:" + encodedRunId + ":meta";
    }

    public String streamEventsKeyByEncoded(int bucket, String encodedRunId) {
        validateBucket(bucket);
        if (encodedRunId == null || encodedRunId.isEmpty()) {
            throw new IllegalArgumentException("encodedRunId must not be empty");
        }
        return prefix + "stream:{b" + bucket + "}:" + encodedRunId + ":events";
    }

    public String threadActiveRunKey(String sessionId) {
        String s = encodeId(sessionId, "sessionId");
        return prefix + "thread:{s" + s + "}:active_run";
    }

    // --- Pub/Sub channels ---

    public String streamChannel(String runId) {
        return prefix + "ch:stream:" + encodeId(runId, "runId");
    }

    public String controlChannel(String sessionId) {
        return prefix + "ch:ctrl:" + encodeId(sessionId, "sessionId");
    }

    public String turnWorkChannel() {
        return prefix + "ch:turn:work";
    }

    public String turnTerminalChannel(String turnId) {
        return prefix + "ch:turn:term:" + encodeId(turnId, "turnId");
    }

    /** 部署前缀级定时任务变更提示频道，不包含任务 ID、租户或正文。 */
    public String scheduleChangedChannel() {
        return prefix + "ch:schedule:changed";
    }

    // --- Quota keys (co-located per tenant {tT}) ---

    public String quotaMainKey(String tenantId) {
        return prefix + "quota:{t" + encodeId(normalizeTenantId(tenantId), "tenantId") + "}:main";
    }

    public String quotaSubKey(String tenantId) {
        return prefix + "quota:{t" + encodeId(normalizeTenantId(tenantId), "tenantId") + "}:sub";
    }

    public String quotaRpmKey(String tenantId) {
        return prefix + "quota:{t" + encodeId(normalizeTenantId(tenantId), "tenantId") + "}:rpm";
    }

    public String quotaTpmKey(String tenantId) {
        return prefix + "quota:{t" + encodeId(normalizeTenantId(tenantId), "tenantId") + "}:tpm";
    }

    public String quotaCostKey(String tenantId, LocalDate date) {
        Objects.requireNonNull(date, "date");
        return prefix + "quota:{t" + encodeId(normalizeTenantId(tenantId), "tenantId") + "}:cost:" + date;
    }

    public String quotaUsageSeenKey(String tenantId) {
        return prefix + "quota:{t" + encodeId(normalizeTenantId(tenantId), "tenantId") + "}:usage_seen";
    }

    /** Standalone namespace marker key (NOT placed inside any tenant Lua KEYS list). */
    public String quotaReadyKey() {
        return prefix + "quota:ready";
    }

    /**
     * Computes Redis Cluster CRC16 hash slot (0–16383) matching the cluster specification.
     */
    public static int clusterSlot(String key) {
        Objects.requireNonNull(key, "key");
        int start = key.indexOf('{');
        String hashInput = key;
        if (start >= 0) {
            int end = key.indexOf('}', start + 1);
            if (end > start + 1) {
                hashInput = key.substring(start + 1, end);
            }
        }
        byte[] bytes = hashInput.getBytes(StandardCharsets.UTF_8);
        return crc16Ccitt(bytes) & 0x3FFF;
    }

    private static int crc16Ccitt(byte[] bytes) {
        int crc = 0;
        for (byte b : bytes) {
            crc ^= (b & 0xFF) << 8;
            for (int i = 0; i < 8; i++) {
                if ((crc & 0x8000) != 0) {
                    crc = (crc << 1) ^ 0x1021;
                } else {
                    crc <<= 1;
                }
            }
        }
        return crc & 0xFFFF;
    }

    private static void validateBucket(int bucket) {
        if (bucket < 0 || bucket >= STREAM_BUCKET_COUNT) {
            throw new IllegalArgumentException("bucket out of range [0, " + STREAM_BUCKET_COUNT + "): " + bucket);
        }
    }
}
