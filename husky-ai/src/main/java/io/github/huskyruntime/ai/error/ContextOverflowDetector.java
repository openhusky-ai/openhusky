package io.github.huskyruntime.ai.error;

import io.github.huskyruntime.ai.model.ChatResponse;
import io.github.huskyruntime.ai.model.ModelSpec;
import io.github.huskyruntime.ai.model.StopReason;
import io.github.huskyruntime.ai.model.TokenUsage;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Cross-provider context overflow detector ported from {@code pi-ai/src/utils/overflow.ts}.
 *
 * <p>Covers explicit error message patterns across OpenAI, Anthropic, DeepSeek, LiteLLM,
 * OpenRouter, vLLM, Google, Bedrock, xAI, Groq, Together, llama.cpp, LM Studio, Ollama, and
 * DashScope, while excluding throttling/rate-limit messages via {@link #NON_OVERFLOW_PATTERNS},
 * plus silent overflow ({@code input + cacheRead > contextWindow}) and length-stop zero-output
 * truncation.</p>
 */
public final class ContextOverflowDetector {

    private static final List<Pattern> NON_OVERFLOW_PATTERNS = List.of(
            Pattern.compile("^(?:Throttling error|Service unavailable):", Pattern.CASE_INSENSITIVE),
            Pattern.compile("rate[_ ]?limit", Pattern.CASE_INSENSITIVE),
            Pattern.compile("too many requests", Pattern.CASE_INSENSITIVE),
            Pattern.compile("tokens per min(?:ute)?", Pattern.CASE_INSENSITIVE)
    );

    private static final List<Pattern> OVERFLOW_PATTERNS = List.of(
            Pattern.compile("prompt (?:is )?too long", Pattern.CASE_INSENSITIVE),
            Pattern.compile("prompt exceeds max length", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?<![a-z0-9_])request_too_large(?![a-z0-9_])", Pattern.CASE_INSENSITIVE),
            Pattern.compile("input is too long(?: for requested model)?", Pattern.CASE_INSENSITIVE),
            Pattern.compile("exceeds the context window", Pattern.CASE_INSENSITIVE),
            Pattern.compile("exceeds (?:the )?(?:model'?s )?maximum context length(?: of [\\d,]+ tokens?|\\s*\\([\\d,]+\\))", Pattern.CASE_INSENSITIVE),
            Pattern.compile("maximum context length", Pattern.CASE_INSENSITIVE),
            Pattern.compile("context window exceeded", Pattern.CASE_INSENSITIVE),
            Pattern.compile("input token count.*exceeds the maximum", Pattern.CASE_INSENSITIVE),
            Pattern.compile("maximum prompt length is \\d+", Pattern.CASE_INSENSITIVE),
            Pattern.compile("reduce the length of the messages", Pattern.CASE_INSENSITIVE),
            Pattern.compile("maximum context length is \\d+ tokens", Pattern.CASE_INSENSITIVE),
            Pattern.compile("exceeds (?:the )?maximum allowed input length of [\\d,]+ tokens?", Pattern.CASE_INSENSITIVE),
            Pattern.compile("input \\(\\d+ tokens\\) is longer than the model'?s context length \\(\\d+ tokens\\)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("exceeds the limit of \\d+", Pattern.CASE_INSENSITIVE),
            Pattern.compile("exceeds the available context size", Pattern.CASE_INSENSITIVE),
            Pattern.compile("greater than the context length", Pattern.CASE_INSENSITIVE),
            Pattern.compile("context window exceeds limit", Pattern.CASE_INSENSITIVE),
            Pattern.compile("exceeded model token limit", Pattern.CASE_INSENSITIVE),
            Pattern.compile("too large for model with \\d+ maximum context length", Pattern.CASE_INSENSITIVE),
            Pattern.compile("prompt has [\\d,]+ tokens?, but the configured context size is [\\d,]+ tokens?", Pattern.CASE_INSENSITIVE),
            Pattern.compile("model_context_window_exceeded", Pattern.CASE_INSENSITIVE),
            Pattern.compile("prompt too long; exceeded (?:max )?context length", Pattern.CASE_INSENSITIVE),
            Pattern.compile("range of input length should be", Pattern.CASE_INSENSITIVE),
            Pattern.compile("exceeds maximum input length", Pattern.CASE_INSENSITIVE),
            Pattern.compile("max_tokens.*exceeds", Pattern.CASE_INSENSITIVE),
            Pattern.compile("context[_ ]length[_ ]exceeded", Pattern.CASE_INSENSITIVE),
            Pattern.compile("too many tokens", Pattern.CASE_INSENSITIVE),
            Pattern.compile("token limit exceeded", Pattern.CASE_INSENSITIVE),
            Pattern.compile("^(?:[\\w -]+ API error \\(413\\):|413(?:\\s|:|$))", Pattern.CASE_INSENSITIVE)
    );

    private static final Pattern CEREBRAS_BODYLESS_OVERFLOW_PATTERN =
            Pattern.compile("^4(?:00|13)\\s*(?:status code)?\\s*\\(no body\\)", Pattern.CASE_INSENSITIVE);

    private ContextOverflowDetector() {}

    /**
     * Checks whether an HTTP error status and body indicate a context window or request-size overflow.
     */
    public static boolean isOverflow(int statusCode, String responseBody) {
        return isOverflow(statusCode, responseBody, null);
    }

    /**
     * Checks whether an HTTP error status, body, and optional provider id indicate a context overflow.
     */
    public static boolean isOverflow(int statusCode, String responseBody, String providerId) {
        if (statusCode == 413) {
            return responseBody == null || !matchesAny(NON_OVERFLOW_PATTERNS, responseBody);
        }
        if (statusCode > 0 && statusCode != 400 && statusCode != 422) {
            return false;
        }
        if (isOverflowMessage(responseBody)) {
            return true;
        }
        if ("cerebras".equalsIgnoreCase(providerId) && (statusCode == 400 || statusCode <= 0)) {
            return responseBody == null
                    || responseBody.isBlank()
                    || CEREBRAS_BODYLESS_OVERFLOW_PATTERN.matcher(responseBody).find();
        }
        return false;
    }

    /**
     * Checks whether an error message string matches a known overflow pattern (and no non-overflow pattern).
     */
    public static boolean isOverflowMessage(String errorMessage) {
        if (errorMessage == null || errorMessage.isBlank()) {
            return false;
        }
        if (matchesAny(NON_OVERFLOW_PATTERNS, errorMessage)) {
            return false;
        }
        return matchesAny(OVERFLOW_PATTERNS, errorMessage);
    }

    /**
     * Detects silent overflow ({@code input + cacheRead > contextWindow}) and length-stop
     * zero-output overflow ({@code stopReason == MAX_TOKENS && output == 0 && input + cacheRead >= 0.99 * contextWindow}).
     */
    public static boolean isSilentOverflow(ChatResponse response, int contextWindow) {
        if (response == null) {
            return false;
        }
        return isSilentOverflow(response.stopReason(), response.usage(), contextWindow);
    }

    /**
     * Detects silent overflow or zero-output truncation from stop reason, usage, and context window.
     */
    public static boolean isSilentOverflow(StopReason stopReason, TokenUsage usage, int contextWindow) {
        if (contextWindow <= 0 || usage == null) {
            return false;
        }
        long inputTokens = (long) usage.inputTokens() + usage.cacheReadTokens();
        if (stopReason == StopReason.END_TURN && inputTokens > contextWindow) {
            return true;
        }
        return stopReason == StopReason.MAX_TOKENS
                && usage.outputTokens() == 0
                && inputTokens >= contextWindow * 0.99d;
    }

    /**
     * Checks whether a completed response indicates overflow for the given model spec.
     */
    public static boolean isOverflow(ChatResponse response, ModelSpec model) {
        if (response == null) {
            return false;
        }
        if (response.stopReason() == StopReason.CONTEXT_OVERFLOW) {
            return true;
        }
        return model != null && isSilentOverflow(response, model.contextWindow());
    }

    /**
     * Checks whether a {@link StopReason#MAX_TOKENS} response ended below the requested output cap.
     */
    public static boolean isRecoverableLength(ChatResponse response, int desiredMaxOutput) {
        return response != null
                && response.stopReason() == StopReason.MAX_TOKENS
                && desiredMaxOutput > 0
                && response.usage().outputTokens() < desiredMaxOutput;
    }

    private static boolean matchesAny(List<Pattern> patterns, String text) {
        for (Pattern pattern : patterns) {
            if (pattern.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }
}
