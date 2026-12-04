package dev.openhusky.agui;

import com.sun.net.httpserver.HttpExchange;
import dev.openhusky.core.tool.Principal;

/**
 * SPI for validating or transforming an incoming {@link AgUiRunInput} (for example, normalizing
 * attachments, filtering messages, or injecting server-side context) before execution.
 */
@FunctionalInterface
public interface AgUiInputTransformer {

    /**
     * Transforms the parsed {@link AgUiRunInput}.
     *
     * @param exchange the current JDK HTTP exchange
     * @param input the parsed {@link AgUiRunInput}
     * @param principal the authenticated caller principal, or {@code null} when unauthenticated
     * @return the transformed non-null {@link AgUiRunInput}
     */
    AgUiRunInput transform(HttpExchange exchange, AgUiRunInput input, Principal principal);
}
