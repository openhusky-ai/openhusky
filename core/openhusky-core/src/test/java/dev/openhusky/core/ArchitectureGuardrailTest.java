package dev.openhusky.core;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring HuskyRuntimeAgent stays a zero-framework microkernel.
 */
class ArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky");

    @Test
    void coreAndAiMustNeverDependOnSpringReactorOrLangGraph() {
        noClasses()
                .that().resideInAnyPackage(
                        "dev.openhusky.ai..",
                        "dev.openhusky.session..",
                        "dev.openhusky.core..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework..",
                        "reactor..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..")
                .check(classes);
    }

    @Test
    void aiLayerMustNotDependOnSessionOrCore() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.ai..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.openhusky.session..",
                        "dev.openhusky.core..")
                .check(classes);
    }

    @Test
    void sessionLayerMustNotDependOnCoreJdbcOrSqlite() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.session..")
                .and().resideOutsideOfPackage("dev.openhusky.session.sqlite..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "java.sql..",
                        "javax.sql..",
                        "org.sqlite..",
                        "org.springframework..",
                        "reactor..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..",
                        "dev.openhusky.core..")
                .check(classes);
    }

    @Test
    void sqliteSessionLayerMustNotDependOnSpringReactorOrCore() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.session.sqlite..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework..",
                        "reactor..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..",
                        "dev.openhusky.core..")
                .check(classes);
    }

    @Test
    void coreAiAndSessionMustNeverDependOnOpenTelemetry() {
        noClasses()
                .that().resideInAnyPackage(
                        "dev.openhusky.ai..",
                        "dev.openhusky.session..",
                        "dev.openhusky.core..")
                .should().dependOnClassesThat().resideInAnyPackage("io.opentelemetry..")
                .check(classes);
    }

    @Test
    void coreLayerMustNeverDependOnJdbcOrSqlite() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.core..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "java.sql..",
                        "javax.sql..",
                        "org.sqlite..")
                .check(classes);
    }
}
