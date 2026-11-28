package io.github.huskyruntime.mcp;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring husky-mcp remains a zero-framework pure JDK 21 module.
 */
class McpArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("io.github.huskyruntime.mcp");

    @Test
    void mcpMustNeverDependOnFrameworksNettyJdbcOrExternalMcpSdks() {
        noClasses()
                .that().resideInAPackage("io.github.huskyruntime.mcp..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework..",
                        "reactor..",
                        "io.netty..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..",
                        "java.sql..",
                        "javax.sql..",
                        "org.sqlite..",
                        "io.modelcontextprotocol..")
                .check(classes);
    }
}
