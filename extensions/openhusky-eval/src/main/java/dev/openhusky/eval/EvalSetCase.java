package dev.openhusky.eval;

import java.util.List;
import java.util.Map;

/**
 * Single declarative test case inside an {@link EvalSet}.
 */
public record EvalSetCase(
        String id,
        String description,
        List<String> tags,
        List<EvalTurn> turns,
        EvalExpectation expect,
        String cassettePath,
        ReplayMode replayMode,
        Integer trials,
        Map<String, Object> metadata
) {
    public EvalSetCase {
        id = id != null ? id.trim() : null;
        description = description == null ? "" : description;
        tags = tags == null ? List.of() : List.copyOf(tags);
        turns = turns == null ? List.of() : List.copyOf(turns);
        expect = expect != null ? expect : EvalExpectation.empty();
        cassettePath = (cassettePath == null || cassettePath.isBlank()) ? null : cassettePath.trim();
        metadata = TrajectoryCassette.unmodifiableMap(metadata);
    }

    public ReplayMode effectiveReplayMode() {
        if (replayMode != null) {
            return replayMode;
        }
        return cassettePath != null ? ReplayMode.TOOL_REPLAY : ReplayMode.LIVE;
    }

    public int effectiveTrials(int defaultTrials) {
        return trials != null ? trials : Math.max(1, defaultTrials);
    }
}
