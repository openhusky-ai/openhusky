package dev.openhusky.core.runtime;

import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolSearchCandidate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class ToolDiscoveryIndex {

    record Candidate(AgentTool tool, ToolDiscoveryConfig.Exposure exposure, int originalOrder) {
        String name() {
            return tool.spec().name();
        }
    }

    private ToolDiscoveryIndex() {
    }

    static List<ToolSearchCandidate> toSearchCandidates(List<Candidate> candidates,
                                                        Map<String, String> groupDescriptions) {
        List<ToolSearchCandidate> out = new ArrayList<>(candidates.size());
        for (int i = 0, n = candidates.size(); i < n; i++) {
            Candidate c = candidates.get(i);
            String group = c.exposure().group();
            String groupDesc = group != null ? groupDescriptions.get(group) : null;
            out.add(new ToolSearchCandidate(c.name(), c.tool().spec().description(), group, groupDesc));
        }
        return List.copyOf(out);
    }
}
