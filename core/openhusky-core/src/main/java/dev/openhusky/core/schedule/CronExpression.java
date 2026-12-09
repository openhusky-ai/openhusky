package dev.openhusky.core.schedule;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.BitSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure-JDK, zero-dependency standard 5-field cron expression parser and evaluator
 * ({@code minute hour dayOfMonth month dayOfWeek}).
 *
 * <p>Supports {@code *}, {@code *\/step}, {@code a-b}, {@code a-b/step}, {@code a/step},
 * comma-separated lists, month aliases ({@code JAN}–{@code DEC}), day-of-week aliases
 * ({@code SUN}–{@code SAT}, with both {@code 0} and {@code 7} mapped to Sunday), and
 * standard Vixie-cron DOM/DOW union semantics when both day-of-month and day-of-week
 * are restricted.</p>
 */
public final class CronExpression {

    private static final int MAX_SEARCH_YEARS = 4;

    private static final Map<String, Integer> MONTH_ALIASES = Map.ofEntries(
            Map.entry("JAN", 1), Map.entry("FEB", 2), Map.entry("MAR", 3), Map.entry("APR", 4),
            Map.entry("MAY", 5), Map.entry("JUN", 6), Map.entry("JUL", 7), Map.entry("AUG", 8),
            Map.entry("SEP", 9), Map.entry("OCT", 10), Map.entry("NOV", 11), Map.entry("DEC", 12)
    );

    private static final Map<String, Integer> DOW_ALIASES = Map.of(
            "SUN", 0, "MON", 1, "TUE", 2, "WED", 3, "THU", 4, "FRI", 5, "SAT", 6
    );

    private final String expression;
    private final BitSet minutes;
    private final BitSet hours;
    private final BitSet daysOfMonth;
    private final BitSet months;
    private final BitSet daysOfWeek;
    private final boolean domWildcard;
    private final boolean dowWildcard;

    private CronExpression(String expression,
                           BitSet minutes,
                           BitSet hours,
                           BitSet daysOfMonth,
                           BitSet months,
                           BitSet daysOfWeek,
                           boolean domWildcard,
                           boolean dowWildcard) {
        this.expression = expression;
        this.minutes = minutes;
        this.hours = hours;
        this.daysOfMonth = daysOfMonth;
        this.months = months;
        this.daysOfWeek = daysOfWeek;
        this.domWildcard = domWildcard;
        this.dowWildcard = dowWildcard;
    }

    public static CronExpression parse(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("Cron expression must not be blank");
        }
        String trimmed = expression.trim();
        String[] fields = trimmed.split("\\s+");
        if (fields.length != 5) {
            throw new IllegalArgumentException(
                    "Cron expression must have exactly 5 fields (minute hour dayOfMonth month dayOfWeek): '"
                            + expression + "'");
        }

        BitSet minutes = parseField(fields[0], 0, 59, null, false, "minute");
        BitSet hours = parseField(fields[1], 0, 23, null, false, "hour");
        BitSet daysOfMonth = parseField(fields[2], 1, 31, null, false, "dayOfMonth");
        BitSet months = parseField(fields[3], 1, 12, MONTH_ALIASES, false, "month");
        BitSet daysOfWeek = parseField(fields[4], 0, 7, DOW_ALIASES, true, "dayOfWeek");

        boolean domWildcard = isUnrestrictedWildcard(fields[2]);
        boolean dowWildcard = isUnrestrictedWildcard(fields[4]);

        return new CronExpression(trimmed, minutes, hours, daysOfMonth, months, daysOfWeek, domWildcard, dowWildcard);
    }

    public String expression() {
        return expression;
    }

    /**
     * Computes the next firing instant strictly after {@code after} within a bounded 4-year search
     * horizon (returning {@link Optional#empty()} for impossible schedules such as Feb 30).
     *
     * <p>Progression runs strictly in {@link LocalDateTime} to enforce DST-safe semantics (RFC-019 §4.1):
     * spring-forward gaps are explicitly skipped, and fall-back overlaps resolve to the earlier offset
     * with strict {@code candidate.toInstant().isAfter(after.toInstant())} enforcement so ambiguous
     * wall-clock times never double-fire.</p>
     */
    public Optional<ZonedDateTime> nextAfter(ZonedDateTime after) {
        Objects.requireNonNull(after, "after");
        ZoneId zone = after.getZone();
        ZoneRules rules = zone.getRules();
        Instant afterInstant = after.toInstant();

        LocalDateTime candidate = after.toLocalDateTime().truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
        LocalDateTime limit = candidate.plusYears(MAX_SEARCH_YEARS);

        while (!candidate.isAfter(limit)) {
            int month = candidate.getMonthValue();
            if (!months.get(month)) {
                int nextMonth = months.nextSetBit(month + 1);
                if (nextMonth < 0) {
                    candidate = LocalDateTime.of(candidate.getYear() + 1, months.nextSetBit(1), 1, 0, 0);
                } else {
                    candidate = LocalDateTime.of(candidate.getYear(), nextMonth, 1, 0, 0);
                }
                continue;
            }

            if (!matchesDay(candidate)) {
                candidate = candidate.plusDays(1).withHour(0).withMinute(0);
                continue;
            }

            int hour = candidate.getHour();
            if (!hours.get(hour)) {
                int nextHour = hours.nextSetBit(hour + 1);
                if (nextHour < 0) {
                    candidate = candidate.plusDays(1).withHour(0).withMinute(0);
                } else {
                    candidate = candidate.withHour(nextHour).withMinute(0);
                }
                continue;
            }

            int minute = candidate.getMinute();
            if (!minutes.get(minute)) {
                int nextMinute = minutes.nextSetBit(minute + 1);
                if (nextMinute < 0) {
                    candidate = candidate.plusHours(1).withMinute(0);
                } else {
                    candidate = candidate.withMinute(nextMinute);
                }
                continue;
            }

            ZoneOffsetTransition transition = rules.getTransition(candidate);
            if (transition != null && transition.isGap()) {
                candidate = transition.getDateTimeAfter();
                continue;
            }

            ZonedDateTime resolved = ZonedDateTime.ofLocal(candidate, zone, null);
            if (!resolved.toInstant().isAfter(afterInstant)) {
                candidate = candidate.plusMinutes(1);
                continue;
            }

            return Optional.of(resolved);
        }
        return Optional.empty();
    }

    private boolean matchesDay(LocalDateTime dt) {
        boolean domMatch = daysOfMonth.get(dt.getDayOfMonth());
        boolean dowMatch = daysOfWeek.get(toCronDayOfWeek(dt.getDayOfWeek()));
        if (domWildcard && dowWildcard) {
            return true;
        }
        if (domWildcard) {
            return dowMatch;
        }
        if (dowWildcard) {
            return domMatch;
        }
        // Standard Vixie-cron semantics: when both DOM and DOW are restricted, match EITHER.
        return domMatch || dowMatch;
    }

    private static int toCronDayOfWeek(DayOfWeek dow) {
        int iso = dow.getValue(); // MON=1 .. SUN=7
        return iso == 7 ? 0 : iso;
    }

    private static boolean isUnrestrictedWildcard(String raw) {
        String s = raw.trim();
        return "*".equals(s) || "?".equals(s);
    }

    private static BitSet parseField(String raw,
                                     int min,
                                     int max,
                                     Map<String, Integer> aliases,
                                     boolean normalizeSundaySeven,
                                     String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Empty cron " + fieldName + " field");
        }
        BitSet bits = new BitSet(max + 1);
        String[] parts = raw.split(",", -1);
        for (String part : parts) {
            if (part.isBlank()) {
                throw new IllegalArgumentException("Empty list item in cron " + fieldName + " field: '" + raw + "'");
            }
            parsePart(part.trim(), min, max, aliases, normalizeSundaySeven, fieldName, bits);
        }
        if (bits.isEmpty()) {
            throw new IllegalArgumentException("Cron " + fieldName + " field matches no values: '" + raw + "'");
        }
        return bits;
    }

    private static void parsePart(String part,
                                  int min,
                                  int max,
                                  Map<String, Integer> aliases,
                                  boolean normalizeSundaySeven,
                                  String fieldName,
                                  BitSet bits) {
        String rangeExpr = part;
        int step = 1;
        int slashIdx = part.indexOf('/');
        if (slashIdx >= 0) {
            if (part.indexOf('/', slashIdx + 1) >= 0) {
                throw new IllegalArgumentException("Invalid step syntax in cron " + fieldName + ": '" + part + "'");
            }
            rangeExpr = part.substring(0, slashIdx);
            String stepStr = part.substring(slashIdx + 1);
            step = parseStrictInt(stepStr, fieldName, part);
            if (step <= 0) {
                throw new IllegalArgumentException("Cron step must be positive in " + fieldName + ": '" + part + "'");
            }
        }

        int start;
        int end;
        if ("*".equals(rangeExpr) || "?".equals(rangeExpr)) {
            start = min;
            end = normalizeSundaySeven ? 6 : max;
        } else {
            int dashIdx = rangeExpr.indexOf('-');
            if (dashIdx >= 0) {
                if (rangeExpr.indexOf('-', dashIdx + 1) >= 0) {
                    throw new IllegalArgumentException("Invalid range in cron " + fieldName + ": '" + part + "'");
                }
                String startToken = rangeExpr.substring(0, dashIdx);
                String endToken = rangeExpr.substring(dashIdx + 1);
                start = parseAtom(startToken, min, max, aliases, fieldName, part);
                end = parseAtom(endToken, min, max, aliases, fieldName, part);
                if (normalizeSundaySeven && start > 0 && end == 0 && "SUN".equalsIgnoreCase(endToken.trim())) {
                    end = 7;
                }
                if (start > end) {
                    throw new IllegalArgumentException("Cron range start > end in " + fieldName + ": '" + part + "'");
                }
            } else {
                start = parseAtom(rangeExpr, min, max, aliases, fieldName, part);
                end = (slashIdx >= 0) ? (normalizeSundaySeven ? 6 : max) : start;
            }
        }

        for (int v = start; v <= end; v += step) {
            int normalized = (normalizeSundaySeven && v == 7) ? 0 : v;
            bits.set(normalized);
        }
    }

    private static int parseAtom(String token,
                                 int min,
                                 int max,
                                 Map<String, Integer> aliases,
                                 String fieldName,
                                 String fullPart) {
        if (token.isEmpty()) {
            throw new IllegalArgumentException("Empty value in cron " + fieldName + ": '" + fullPart + "'");
        }
        String upper = token.toUpperCase(Locale.ROOT);
        if (aliases != null && aliases.containsKey(upper)) {
            return aliases.get(upper);
        }
        int val = parseStrictInt(token, fieldName, fullPart);
        if (val < min || val > max) {
            throw new IllegalArgumentException(
                    "Cron " + fieldName + " value " + val + " out of range [" + min + ".." + max + "] in '"
                            + fullPart + "'");
        }
        return val;
    }

    private static int parseStrictInt(String s, String fieldName, String fullPart) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid integer in cron " + fieldName + ": '" + fullPart + "'", ex);
        }
    }

    @Override
    public String toString() {
        return expression;
    }
}
