package dev.openhusky.cluster.redis;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Low-cardinality operational metrics for {@link RedisClusterOverlay} (RFC-031 §5.6).
 *
 * <p>NEVER stores raw tenant IDs, session IDs, turn IDs, or credentials.</p>
 */
public final class RedisOverlayMetrics {

    private final AtomicLong pubSubReconnects = new AtomicLong();
    private final AtomicLong pubSubNotifications = new AtomicLong();
    private final AtomicLong catchUpRuns = new AtomicLong();
    private final AtomicLong catchUpCoalesced = new AtomicLong();
    private final AtomicLong streamMissingSkipped = new AtomicLong();
    private final AtomicLong streamCorrupted = new AtomicLong();
    private final AtomicLong streamStaleRejected = new AtomicLong();
    private final AtomicLong streamAmbiguousWrites = new AtomicLong();
    private final AtomicLong streamReaperScanned = new AtomicLong();
    private final AtomicLong streamReaperDeleted = new AtomicLong();
    private final AtomicLong streamReaperSkipped = new AtomicLong();
    private final AtomicLong streamFlushProofUnconfirmed = new AtomicLong();
    private final AtomicLong controlPublishFailures = new AtomicLong();
    private final AtomicLong controlFallbackPolls = new AtomicLong();
    private final AtomicLong wakeupWorkPublished = new AtomicLong();
    private final AtomicLong wakeupWorkCoalesced = new AtomicLong();
    private final AtomicLong wakeupTerminalPublished = new AtomicLong();
    private final AtomicLong scheduleChangedPublished = new AtomicLong();
    private final AtomicLong scheduleChangedPublishFailures = new AtomicLong();
    private final AtomicLong quotaRenewFailures = new AtomicLong();
    private final AtomicLong quotaLeaseLost = new AtomicLong();
    private final AtomicLong quotaDenied = new AtomicLong();
    private final AtomicLong quotaFailOpenAllowed = new AtomicLong();
    private final AtomicLong quotaUnconfirmedUsage = new AtomicLong();
    private final AtomicLong quotaReadyMissing = new AtomicLong();

    public void incPubSubReconnects() { pubSubReconnects.incrementAndGet(); }
    public void incPubSubNotifications() { pubSubNotifications.incrementAndGet(); }
    public void incCatchUpRuns() { catchUpRuns.incrementAndGet(); }
    public void incCatchUpCoalesced() { catchUpCoalesced.incrementAndGet(); }
    public void incStreamMissingSkipped() { streamMissingSkipped.incrementAndGet(); }
    public void incStreamCorrupted() { streamCorrupted.incrementAndGet(); }
    public void incStreamStaleRejected() { streamStaleRejected.incrementAndGet(); }
    public void incStreamAmbiguousWrites() { streamAmbiguousWrites.incrementAndGet(); }
    public void addStreamReaperScanned(long n) { streamReaperScanned.addAndGet(n); }
    public void incStreamReaperDeleted() { streamReaperDeleted.incrementAndGet(); }
    public void incStreamReaperSkipped() { streamReaperSkipped.incrementAndGet(); }
    public void incStreamFlushProofUnconfirmed() { streamFlushProofUnconfirmed.incrementAndGet(); }
    public void incControlPublishFailures() { controlPublishFailures.incrementAndGet(); }
    public void incControlFallbackPolls() { controlFallbackPolls.incrementAndGet(); }
    public void incWakeupWorkPublished() { wakeupWorkPublished.incrementAndGet(); }
    public void incWakeupWorkCoalesced() { wakeupWorkCoalesced.incrementAndGet(); }
    public void incWakeupTerminalPublished() { wakeupTerminalPublished.incrementAndGet(); }
    public void incScheduleChangedPublished() { scheduleChangedPublished.incrementAndGet(); }
    public void incScheduleChangedPublishFailures() { scheduleChangedPublishFailures.incrementAndGet(); }
    public void incQuotaRenewFailures() { quotaRenewFailures.incrementAndGet(); }
    public void incQuotaLeaseLost() { quotaLeaseLost.incrementAndGet(); }
    public void incQuotaDenied() { quotaDenied.incrementAndGet(); }
    public void incQuotaFailOpenAllowed() { quotaFailOpenAllowed.incrementAndGet(); }
    public void incQuotaUnconfirmedUsage() { quotaUnconfirmedUsage.incrementAndGet(); }
    public void incQuotaReadyMissing() { quotaReadyMissing.incrementAndGet(); }

    public long pubSubReconnects() { return pubSubReconnects.get(); }
    public long pubSubNotifications() { return pubSubNotifications.get(); }
    public long catchUpRuns() { return catchUpRuns.get(); }
    public long catchUpCoalesced() { return catchUpCoalesced.get(); }
    public long streamMissingSkipped() { return streamMissingSkipped.get(); }
    public long streamCorrupted() { return streamCorrupted.get(); }
    public long streamStaleRejected() { return streamStaleRejected.get(); }
    public long streamAmbiguousWrites() { return streamAmbiguousWrites.get(); }
    public long streamReaperScanned() { return streamReaperScanned.get(); }
    public long streamReaperDeleted() { return streamReaperDeleted.get(); }
    public long streamReaperSkipped() { return streamReaperSkipped.get(); }
    public long streamFlushProofUnconfirmed() { return streamFlushProofUnconfirmed.get(); }
    public long controlPublishFailures() { return controlPublishFailures.get(); }
    public long controlFallbackPolls() { return controlFallbackPolls.get(); }
    public long wakeupWorkPublished() { return wakeupWorkPublished.get(); }
    public long wakeupWorkCoalesced() { return wakeupWorkCoalesced.get(); }
    public long wakeupTerminalPublished() { return wakeupTerminalPublished.get(); }
    public long scheduleChangedPublished() { return scheduleChangedPublished.get(); }
    public long scheduleChangedPublishFailures() { return scheduleChangedPublishFailures.get(); }
    public long quotaRenewFailures() { return quotaRenewFailures.get(); }
    public long quotaLeaseLost() { return quotaLeaseLost.get(); }
    public long quotaDenied() { return quotaDenied.get(); }
    public long quotaFailOpenAllowed() { return quotaFailOpenAllowed.get(); }
    public long quotaUnconfirmedUsage() { return quotaUnconfirmedUsage.get(); }
    public long quotaReadyMissing() { return quotaReadyMissing.get(); }
}
