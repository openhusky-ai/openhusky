package dev.openhusky.core.durable;

import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.core.tool.Principal;

import java.util.List;

/**
 * Optional synchronous admission hook invoked before persisting {@code openhusky_turns.input_json}
 * (RFC-028 §4.2, §8).
 */
@FunctionalInterface
public interface AdmissionInputSanitizer {

    List<ContentBlock> sanitize(Principal principal, String sessionId, List<ContentBlock> inputContent);

    static AdmissionInputSanitizer noop() {
        return (principal, sessionId, inputContent) -> inputContent;
    }
}
