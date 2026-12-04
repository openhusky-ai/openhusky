package dev.openhusky.session.jdbc;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring {@code openhusky-session-jdbc} depends ONLY on
 * {@code openhusky-session} and JDK JDBC APIs — never on {@code openhusky-core},
 * {@code openhusky-agui}, Spring, Reactor, Netty, or JPA/Hibernate.
 */
class SessionJdbcArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky.session.jdbc");

    @Test
    void sessionJdbcMustNeverDependOnCoreAgUiFrameworksOrJpa() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.session.jdbc..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.openhusky.core..",
                        "dev.openhusky.agui..",
                        "dev.openhusky.cluster..",
                        "dev.openhusky.harness..",
                        "org.springframework..",
                        "reactor..",
                        "io.netty..",
                        "jakarta.persistence..",
                        "javax.persistence..",
                        "org.hibernate..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..")
                .check(classes);
    }
}
