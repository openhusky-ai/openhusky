package dev.openhusky.sandbox;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring {@code husky-sandbox} stays a pure JDK 21
 * Execution Plane module with zero framework or sibling-module compile-time coupling.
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
    void sandboxMainSourcesMustNotDependOnSkillsMcpAguiOrSqliteSession() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.sandbox..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.openhusky.skills..",
                        "dev.openhusky.mcp..",
                        "dev.openhusky.agui..",
                        "dev.openhusky.session.sqlite..")
                .check(classes);
    }
}
