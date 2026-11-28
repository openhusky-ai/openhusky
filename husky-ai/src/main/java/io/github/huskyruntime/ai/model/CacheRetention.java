package io.github.huskyruntime.ai.model;

/**
 * Prompt-caching retention policy translated by cache-capable transports
 * (e.g. Anthropic cache_control ephemeral breakpoints, OpenAI prompt_cache_key).
 */
public enum CacheRetention {
    NONE,
    SHORT,
    LONG
}
