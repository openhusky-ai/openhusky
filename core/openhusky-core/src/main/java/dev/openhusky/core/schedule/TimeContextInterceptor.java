package dev.openhusky.core.schedule;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.core.interceptor.StepInterceptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Opt-in {@link StepInterceptor} that injects a compact dynamic time anchor into the tail message
 * whenever a turn is woken by an injected notification (schedule or background subagent) or when
 * elapsed wall-clock time since the previous step exceeds a configurable threshold.
 *
 * <p>NEVER mutates {@link ChatRequest#systemPrompt()}, preserving static prompt-cache prefixes.</p>
 */
public final class TimeContextInterceptor implements StepInterceptor {

    private static final String META_INJECTED = "openhusky.injected";
    private static final int MAX_TRACKED_SESSIONS = 10_000;

    private final Clock clock;
    private final ZoneId zoneId;
    private final Duration elapsedThreshold;
    private final ConcurrentHashMap<String, Instant> lastStepTimestampBySession = new ConcurrentHashMap<>();

    private TimeContextInterceptor(Builder builder) {
        this.clock = builder.clock != null ? builder.clock : Clock.systemUTC();
        this.zoneId = builder.zoneId != null ? builder.zoneId : ZoneId.of("UTC");
        this.elapsedThreshold = builder.elapsedThreshold != null ? builder.elapsedThreshold : Duration.ofMinutes(5);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static TimeContextInterceptor defaults() {
        return builder().build();
    }

    @Override
    public ChatResponse intercept(Context context, Chain next) {
        Instant now = clock.instant();
        Instant previous = lastStepTimestampBySession.put(context.sessionId(), now);
        if (lastStepTimestampBySession.size() > MAX_TRACKED_SESSIONS) {
            lastStepTimestampBySession.clear();
            lastStepTimestampBySession.put(context.sessionId(), now);
        }

        ChatRequest request = context.request();
        List<Message> messages = request.messages();
        if (messages.isEmpty()) {
            return next.proceed(context);
        }

        Message lastMessage = messages.get(messages.size() - 1);
        boolean isInjectedTurn = Boolean.TRUE.equals(lastMessage.metadata().get(META_INJECTED));
        Duration elapsed = previous != null ? Duration.between(previous, now) : null;
        boolean elapsedExceeded = elapsed != null && !elapsed.isNegative() && elapsed.compareTo(elapsedThreshold) >= 0;

        if (!isInjectedTurn && !elapsedExceeded) {
            return next.proceed(context);
        }

        String anchor = formatTimeAnchor(now, elapsed);
        List<Message> updatedMessages = new ArrayList<>(messages);
        if (lastMessage instanceof Message.UserMessage um) {
            List<ContentBlock> updatedBlocks = new ArrayList<>(um.content().size() + 1);
            updatedBlocks.add(new ContentBlock.TextBlock(anchor));
            updatedBlocks.addAll(um.content());
            updatedMessages.set(updatedMessages.size() - 1, new Message.UserMessage(updatedBlocks, um.metadata()));
        } else {
            updatedMessages.add(Message.UserMessage.of(anchor));
        }

        ChatRequest updatedRequest = request.toBuilder()
                .messages(updatedMessages)
                .build();
        return next.proceed(context.withRequest(updatedRequest));
    }

    private String formatTimeAnchor(Instant now, Duration elapsed) {
        ZonedDateTime zdt = now.atZone(zoneId);
        String formattedTime = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(zdt);
        if (elapsed != null && !elapsed.isNegative()) {
            return "<time-context now=\"" + formattedTime + "\" zone=\"" + zoneId.getId()
                    + "\" elapsed=\"" + formatDuration(elapsed) + "\"/>";
        }
        return "<time-context now=\"" + formattedTime + "\" zone=\"" + zoneId.getId() + "\"/>";
    }

    private static String formatDuration(Duration d) {
        long totalSeconds = d.getSeconds();
        if (totalSeconds < 60L) {
            return totalSeconds + "s";
        }
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        if (hours > 0L) {
            return hours + "h" + minutes + "m" + seconds + "s";
        }
        return minutes + "m" + seconds + "s";
    }

    public static final class Builder {
        private Clock clock = Clock.systemUTC();
        private ZoneId zoneId = ZoneId.of("UTC");
        private Duration elapsedThreshold = Duration.ofMinutes(5);

        private Builder() {}

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public Builder zoneId(ZoneId zoneId) {
            this.zoneId = Objects.requireNonNull(zoneId, "zoneId");
            return this;
        }

        public Builder elapsedThreshold(Duration elapsedThreshold) {
            if (elapsedThreshold != null && elapsedThreshold.isNegative()) {
                throw new IllegalArgumentException("elapsedThreshold must not be negative");
            }
            this.elapsedThreshold = elapsedThreshold;
            return this;
        }

        public TimeContextInterceptor build() {
            return new TimeContextInterceptor(this);
        }
    }
}
