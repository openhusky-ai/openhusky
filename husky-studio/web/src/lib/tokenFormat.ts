import type { TokenUsage } from './types';

/**
 * Sum the three disjoint prompt-side billing buckets (uncached + cache read + cache write).
 */
export function billedInputTokens(usage: TokenUsage): number {
  return (
    Math.max(0, usage.inputTokens) +
    Math.max(0, usage.cacheReadTokens) +
    Math.max(0, usage.cacheWriteTokens)
  );
}

/**
 * Exact aggregate token total across prompt-side buckets plus output.
 * Falls back to summing the buckets if a legacy record omitted cache counts from totalTokens.
 */
export function totalUsageTokens(usage: TokenUsage): number {
  const summed = billedInputTokens(usage) + Math.max(0, usage.outputTokens);
  return Math.max(Math.max(0, usage.totalTokens), summed);
}

/**
 * Compact token count matching DSH style: 517 / 12.2K / 517K / 1.5M.
 */
export function formatCompactTokenCount(value: number): string {
  const safe = Math.max(0, Math.round(value));
  const scaled = (candidate: number): string => {
    if (candidate >= 100) return String(Math.round(candidate));
    const rounded = Math.round(candidate * 10) / 10;
    return Number.isInteger(rounded) ? String(rounded) : rounded.toFixed(1);
  };
  if (safe < 1_000) return String(safe);
  if (safe < 1_000_000) return `${scaled(safe / 1_000)}K`;
  return `${scaled(safe / 1_000_000)}M`;
}

/**
 * Honest cache-hit ratio of prompt-side input (never falsely rounds a partial hit to 100%).
 * Returns null when there is no prompt input or no cache read tokens.
 */
export function formatCacheHitPercent(
  cacheReadTokens: number,
  promptTokens: number,
  decimalPlaces: 0 | 1 = 1,
): string | null {
  if (promptTokens <= 0 || cacheReadTokens <= 0) return null;
  if (cacheReadTokens >= promptTokens) return '100';

  const ratio = (cacheReadTokens / promptTokens) * 100;
  const factor = decimalPlaces === 0 ? 1 : 10;
  const rounded = Math.round(ratio * factor) / factor;

  if (rounded >= 100) {
    // Partial hit that would round to 100%: clamp honestly below 100
    return decimalPlaces === 0 ? '99' : '99.9';
  }
  if (decimalPlaces === 0) return String(Math.round(rounded));
  return Number.isInteger(rounded) ? String(rounded) : rounded.toFixed(1);
}
