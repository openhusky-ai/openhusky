package dev.openhusky.mcp;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring husky-mcp remains a zero-framework pure JDK 17+/21+ module.
 */
class McpArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky.mcp");

    @Test
    void mcpMustNeverDependOnFrameworksServletJdbcOrExternalMcpSdks() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.mcp..")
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
                        "jakarta.persistence..",
                        "javax.persistence..",
                        "org.hibernate..",
                        "io.modelcontextprotocol..")
                .check(classes);
    }

    @Test
    void mcpMustNeverDependOnSiblingProtocolExtensionClusterSpringOrHarnessModules() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.mcp..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.openhusky.agui..",
                        "dev.openhusky.a2a..",
                        "dev.openhusky.otel..",
                        "dev.openhusky.skills..",
                        "dev.openhusky.sandbox..",
                        "dev.openhusky.eval..",
                        "dev.openhusky.flow..",
                        "dev.openhusky.devui..",
                        "dev.openhusky.cluster..",
                        "dev.openhusky.spring..",
                        "dev.openhusky.harness..")
                .check(classes);
    }
}
