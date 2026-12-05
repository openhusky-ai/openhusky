package dev.openhusky.a2a;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring {@code openhusky-a2a} remains a zero-framework,
 * zero-servlet, zero-JDBC outer protocol module depending strictly on {@code openhusky-core}.
 */
class A2aArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky.a2a");

    @Test
    void a2aMustNeverDependOnFrameworksServletsJdbcOrSiblingModules() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.a2a..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework..",
                        "reactor..",
                        "io.netty..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..",
                        "jakarta.servlet..",
                        "javax.servlet..",
                        "java.sql..",
                        "javax.sql..",
                        "org.sqlite..",
                        "dev.openhusky.mcp..",
                        "dev.openhusky.agui..",
                        "dev.openhusky.skills..",
                        "dev.openhusky.sandbox..",
                        "dev.openhusky.cluster..",
                        "dev.openhusky.harness..",
                        "dev.openhusky.session.jdbc..",
                        "dev.openhusky.session.sqlite..",
                        "dev.openhusky.spring..")
                .check(classes);
    }
}
