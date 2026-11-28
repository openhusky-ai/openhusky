package io.github.huskyruntime.ai.error;

import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.Message;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;
import io.github.huskyruntime.ai.provider.ContextOverflowException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

import static org.junit.jupiter.api.Assertions.*;

class ErrorClassificationTest {

    @Test
    void detectsCrossProviderContextOverflowsAndExcludesRateLimitFalsePositives() {
        assertTrue(ContextOverflowDetector.isOverflow(400,
                "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"This model's maximum context length is 128000 tokens.\"}}"));
        assertTrue(ContextOverflowDetector.isOverflow(400,
                "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"prompt is too long: 213462 tokens > 200000 maximum\"}}"));
        assertTrue(ContextOverflowDetector.isOverflow(400,
                "{\"error\":{\"message\":\"input is too long for requested model\"}}"));
        assertTrue(ContextOverflowDetector.isOverflow(413, ""));
        assertTrue(ContextOverflowDetector.isOverflow(400,
                "{\"error\":{\"type\":\"request_too_large\",\"message\":\"Request exceeds the maximum size\"}}"));
        assertTrue(ContextOverflowDetector.isOverflow(400,
                "Your input exceeds the context window of this model"));
        assertTrue(ContextOverflowDetector.isOverflow(422,
                "Input length (265330) exceeds model's maximum context length (262144)."));
        assertTrue(ContextOverflowDetector.isOverflow(400,
                "Range of input length should be [1, 32768]"));

        // Non-overflow exclusion (TPM / throttling errors mentioning "too many tokens")
        assertFalse(ContextOverflowDetector.isOverflow(400,
                "Rate limit reached: too many tokens per minute"));
        assertFalse(ContextOverflowDetector.isOverflow(400,
                "Throttling error: Too many tokens, please wait before trying again."));
        assertFalse(ContextOverflowDetector.isOverflow(400,
                "Too many requests: token limit exceeded temporarily"));

        // Silent overflow (z.ai style) and zero-output length truncation (MiMo style)
        ChatResponse silent = new ChatResponse(Message.AssistantMessage.text("ok"),
                StopReason.END_TURN, new TokenUsage(120_000, 100, 10_000, 0), "glm-4");
        assertTrue(ContextOverflowDetector.isSilentOverflow(silent, 128_000));

        ChatResponse truncated = new ChatResponse(Message.AssistantMessage.text(""),
                StopReason.MAX_TOKENS, new TokenUsage(127_500, 0, 0, 0), "mimo");
        assertTrue(ContextOverflowDetector.isSilentOverflow(truncated, 128_000));
        assertFalse(ContextOverflowDetector.isSilentOverflow(
                new ChatResponse(Message.AssistantMessage.text("partial"),
                        StopReason.MAX_TOKENS, new TokenUsage(10_000, 500, 0, 0), "gpt-4o"),
                128_000));
    }

    @Test
    void classifiesHttpErrorsAndParsesRetryAfterFormats() {
        LlmException overflow = HttpErrorClassifier.classify("openai", 400,
                "{\"error\":{\"code\":\"context_length_exceeded\",\"message\":\"maximum context length exceeded\"}}", null);
        assertInstanceOf(ContextOverflowException.class, overflow);
        assertFalse(overflow.isRetryable());

        LlmException auth401 = HttpErrorClassifier.classify("anthropic", 401, "{\"error\":{\"message\":\"Invalid key\"}}", null);
        assertInstanceOf(AuthException.class, auth401);
        assertFalse(auth401.isRetryable());

        LlmException auth403 = HttpErrorClassifier.classify("openai", 403, "Forbidden", null);
        assertInstanceOf(AuthException.class, auth403);

        // Rate limit with integer seconds Retry-After
        LlmException rateInt = HttpErrorClassifier.classify("openai", 429, "{\"error\":{\"message\":\"slow down\"}}", "15");
        assertInstanceOf(RateLimitException.class, rateInt);
        assertTrue(rateInt.isRetryable());
        assertEquals(Duration.ofSeconds(15), ((RateLimitException) rateInt).retryAfter().orElseThrow());

        // Rate limit with RFC-1123 HTTP-date Retry-After
        Instant fixedNow = Instant.parse("2026-06-01T12:00:00Z");
        Clock fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC);
        String httpDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(
                ZonedDateTime.ofInstant(fixedNow.plusSeconds(42), ZoneOffset.UTC));
        LlmException rateDate = HttpErrorClassifier.classify("anthropic", 429, "rate limited", httpDate, fixedClock);
        assertInstanceOf(RateLimitException.class, rateDate);
        assertEquals(Duration.ofSeconds(42), ((RateLimitException) rateDate).retryAfter().orElseThrow());

        // Transient server errors (500/502/503/529/408/425)
        for (int code : new int[]{408, 425, 500, 502, 503, 504, 529}) {
            LlmException ex = HttpErrorClassifier.classify("anthropic", code, "overloaded", null);
            assertInstanceOf(TransientLlmException.class, ex, "Expected TransientLlmException for status " + code);
            assertTrue(ex.isRetryable());
        }

        // Other 4xx -> InvalidRequestException
        LlmException badReq = HttpErrorClassifier.classify("openai", 400, "{\"error\":{\"message\":\"missing model\"}}", null);
        assertInstanceOf(InvalidRequestException.class, badReq);
        assertFalse(badReq.isRetryable());
    }
}
