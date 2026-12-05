package dev.openhusky.sandbox.instabox;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring {@code openhusky-sandbox-instabox} stays a pure JDK 17+
 * Tier L4 sandbox extension depending strictly on {@code openhusky-sandbox} with zero frameworks,
 * container SDKs, JDBC, Servlet API, or sibling extension coupling.
 */
class InstaBoxSandboxArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky.sandbox.instabox");

    @Test
    void instaboxMustNeverDependOnFrameworksServletsJdbcContainerSdksOrSiblingModules() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.sandbox.instabox..")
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
                        "org.yaml.snakeyaml..",
                        "dev.openhusky.mcp..",
                        "dev.openhusky.agui..",
                        "dev.openhusky.a2a..",
                        "dev.openhusky.skills..",
                        "dev.openhusky.cluster..",
                        "dev.openhusky.harness..",
                        "dev.openhusky.session.jdbc..",
                        "dev.openhusky.session.sqlite..",
                        "dev.openhusky.spring..")
                .check(classes);
    }
}
