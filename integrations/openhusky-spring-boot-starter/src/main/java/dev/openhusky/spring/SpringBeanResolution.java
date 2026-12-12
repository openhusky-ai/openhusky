package dev.openhusky.spring;

import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Fail-fast optional single-bean resolution for Spring Boot auto-configurations.
 *
 * <p>Unlike {@link ObjectProvider#getIfUnique()} (which silently returns {@code null} when
 * multiple non-{@code @Primary} beans exist), {@link #resolveOptionalUnique} fails fast with an
 * actionable message so quota, security, storage, dialect, and cluster hooks are never silently
 * skipped due to bean ambiguity.</p>
 */
final class SpringBeanResolution {

    private SpringBeanResolution() {}

    static <T> T resolveOptionalUnique(ObjectProvider<T> provider, Class<T> type, String hint) {
        try {
            return provider.getIfAvailable();
        } catch (NoUniqueBeanDefinitionException ex) {
            throw new IllegalStateException(
                    "Multiple " + type.getSimpleName() + " beans found with no @Primary candidate. " + hint, ex);
        }
    }
}
