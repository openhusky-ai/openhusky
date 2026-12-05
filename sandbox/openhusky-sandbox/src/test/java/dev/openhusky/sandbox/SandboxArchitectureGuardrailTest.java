package dev.openhusky.sandbox;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring {@code openhusky-sandbox} stays a pure JDK 17+
 * vendor-neutral Execution Plane module with zero framework or sibling-module compile-time coupling.
 */
class SandboxArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky.sandbox");

    @Test
    void sandboxMustNeverDependOnFrameworksContainersLibsJdbcOrTtl() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.sandbox..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework..",
                        "reactor..",
                        "io.netty..",
                        "jakarta.servlet..",
                        "javax.servlet..",
                        "java.sql..",
                        "javax.sql..",
                        "org.sqlite..",
                        "com.github.dockerjava..",
                        "org.zeroturnaround..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..",
                        "org.yaml.snakeyaml..")
                .check(classes);
    }

    @Test
    void sandboxMainSourcesMustNotDependOnSiblingOrDownstreamModules() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.sandbox..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.openhusky.skills..",
                        "dev.openhusky.mcp..",
                        "dev.openhusky.agui..",
                        "dev.openhusky.a2a..",
                        "dev.openhusky.cluster..",
                        "dev.openhusky.harness..",
                        "dev.openhusky.session.jdbc..",
                        "dev.openhusky.session.sqlite..",
                        "dev.openhusky.spring..")
                .check(classes);
    }

    @Test
    void sandboxMustRemainVendorNeutralWithinCoreAndRemoteSpiPackages() {
        classes()
                .that().resideInAPackage("dev.openhusky.sandbox..")
                .should().resideInAnyPackage(
                        "dev.openhusky.sandbox",
                        "dev.openhusky.sandbox.remote")
                .check(classes);
    }
}
