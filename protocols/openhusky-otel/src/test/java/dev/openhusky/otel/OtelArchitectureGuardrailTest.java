package dev.openhusky.otel;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring {@code openhusky-otel} depends only on
 * {@code openhusky-core}, {@code opentelemetry-api}, and {@code slf4j-api} in main scope.
 */
class OtelArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky.otel");

    @Test
    void otelMainMustNeverDependOnSdkFrameworksServletsJdbcTtlOrSiblingModules() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.otel..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.opentelemetry.sdk..",
                        "io.micrometer..",
                        "org.springframework..",
                        "reactor..",
                        "io.netty..",
                        "jakarta.servlet..",
                        "javax.servlet..",
                        "java.sql..",
                        "javax.sql..",
                        "org.sqlite..",
                        "com.alibaba.ttl..",
                        "org.bsc.langgraph4j..",
                        "dev.openhusky.mcp..",
                        "dev.openhusky.agui..",
                        "dev.openhusky.skills..",
                        "dev.openhusky.sandbox..",
                        "dev.openhusky.eval..",
                        "dev.openhusky.studio..",
                        "dev.openhusky.harness..")
                .check(classes);
    }
}
