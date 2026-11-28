package io.github.huskyruntime.core;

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
            .importPackages("io.github.huskyruntime");

    @Test
    void coreAndAiMustNeverDependOnSpringReactorOrLangGraph() {
        noClasses()
                .that().resideInAnyPackage(
                        "io.github.huskyruntime.ai..",
                        "io.github.huskyruntime.session..",
                        "io.github.huskyruntime.core..")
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
                .that().resideInAPackage("io.github.huskyruntime.ai..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.github.huskyruntime.session..",
                        "io.github.huskyruntime.core..")
                .check(classes);
    }

    @Test
    void sessionLayerMustNotDependOnCoreJdbcOrSqlite() {
        noClasses()
                .that().resideInAPackage("io.github.huskyruntime.session..")
                .and().resideOutsideOfPackage("io.github.huskyruntime.session.sqlite..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "java.sql..",
                        "javax.sql..",
                        "org.sqlite..",
                        "org.springframework..",
                        "reactor..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..",
                        "io.github.huskyruntime.core..")
                .check(classes);
    }

    @Test
    void sqliteSessionLayerMustNotDependOnSpringReactorOrCore() {
        noClasses()
                .that().resideInAPackage("io.github.huskyruntime.session.sqlite..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework..",
                        "reactor..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..",
                        "io.github.huskyruntime.core..")
                .check(classes);
    }
}
