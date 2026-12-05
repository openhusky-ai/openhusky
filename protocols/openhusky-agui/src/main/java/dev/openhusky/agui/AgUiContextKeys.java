package dev.openhusky.agui;

/**
 * Standard {@link dev.openhusky.core.tool.ToolContext#attributes()} keys auto-injected by
 * {@link AgUiRunner} from the incoming {@link AgUiRunInput}.
 *
 * <p>{@code forwardedProps} are intentionally NEVER auto-injected because they are untrusted
 * client input; extract and validate any needed properties explicitly via
 * {@link AgUiRunOptionsResolver}.</p>
 */
public final class AgUiContextKeys {

    public static final String STATE = "agui.state";
    public static final String CONTEXT = "agui.context";
    public static final String THREAD_ID = "agui.threadId";
    public static final String RUN_ID = "agui.runId";

    private AgUiContextKeys() {}
}
