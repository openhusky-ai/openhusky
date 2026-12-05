package dev.openhusky.cluster.jdbc;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring {@code openhusky-cluster-jdbc} stays pure JDK JDBC
 * with zero Spring/Reactor/Netty/JPA/Harness contamination, keeps {@code openhusky-agui}
 * isolated to {@code dev.openhusky.cluster.jdbc.agui}, and keeps {@code openhusky-a2a}
 * isolated to {@code dev.openhusky.cluster.jdbc.a2a}.
 */
class ClusterJdbcArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky.cluster.jdbc");

    @Test
    void clusterJdbcMustNeverDependOnFrameworksJpaOrHarness() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.cluster.jdbc..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework..",
                        "reactor..",
                        "io.netty..",
                        "jakarta.persistence..",
                        "javax.persistence..",
                        "org.hibernate..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..",
                        "dev.openhusky.harness..")
                .check(classes);
    }

    @Test
    void nonAgUiClusterJdbcClassesMustNotDependOnAgUi() {
        noClasses()
                .that().resideInAnyPackage("dev.openhusky.cluster.jdbc", "dev.openhusky.cluster.jdbc.a2a..")
                .should().dependOnClassesThat().resideInAPackage("dev.openhusky.agui..")
                .check(classes);
    }

    @Test
    void nonA2aClusterJdbcClassesMustNotDependOnA2a() {
        noClasses()
                .that().resideInAnyPackage("dev.openhusky.cluster.jdbc", "dev.openhusky.cluster.jdbc.agui..")
                .should().dependOnClassesThat().resideInAPackage("dev.openhusky.a2a..")
                .check(classes);
    }
}
