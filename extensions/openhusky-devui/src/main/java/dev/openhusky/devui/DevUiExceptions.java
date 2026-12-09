package dev.openhusky.devui;

/**
 * Domain exceptions thrown by {@link DevUiApiService} and mapped cleanly to HTTP status codes
 * by standalone JDK HTTP and Spring MVC transports.
 */
public final class DevUiExceptions {

    private DevUiExceptions() {}

    /** HTTP 404 Not Found (unknown agent, session, or entry). */
    public static final class DevUiNotFoundException extends RuntimeException {
        public DevUiNotFoundException(String message) {
            super(message);
        }
    }

    /** HTTP 403 Forbidden (mutating endpoint invoked while DevUI is configured in readOnly mode). */
    public static final class DevUiReadOnlyException extends RuntimeException {
        public DevUiReadOnlyException(String message) {
            super(message);
        }
    }

    /** HTTP 501 Not Implemented (optional capability such as openhusky-eval is not on the classpath). */
    public static final class DevUiCapabilityUnavailableException extends RuntimeException {
        public DevUiCapabilityUnavailableException(String message) {
            super(message);
        }
    }
}
