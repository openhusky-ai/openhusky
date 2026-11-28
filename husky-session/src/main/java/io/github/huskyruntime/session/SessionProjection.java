package io.github.huskyruntime.session;

import io.github.huskyruntime.ai.model.Message;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Single-pass projection of an ordered session branch produced by {@link SessionProjector#project(List)}.
 */
public record SessionProjection(
        List<Message> messages,
        Map<String, Map<String, Object>> state,
        String title,
        SessionEntry.ModelChangeEntry activeModel
) {
    public SessionProjection {
        messages = messages == null ? List.of() : List.copyOf(messages);
        if (state == null || state.isEmpty()) {
            state = Map.of();
        } else {
            Map<String, Map<String, Object>> copy = new LinkedHashMap<>(state.size());
            for (Map.Entry<String, Map<String, Object>> entry : state.entrySet()) {
                Map<String, Object> ns = entry.getValue();
                copy.put(entry.getKey(), ns == null || ns.isEmpty()
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(ns)));
            }
            state = Collections.unmodifiableMap(copy);
        }
    }
}
