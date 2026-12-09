package dev.openhusky.eval;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring {@code openhusky-eval} remains a standalone
 * pure-JDK 17+ extension depending strictly on {@code openhusky-core} (+ transitive core/ai/session/jackson/slf4j)
 * with zero Spring, Reactor, Netty, JDBC, Servlet, OpenTelemetry, or sibling extension imports.
 */
class EvalArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky.eval");

    @Test
    void evalMainMustNeverDependOnFrameworksOtelJdbcServletsOrSiblingModules() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.eval..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.opentelemetry..",
                        "org.springframework..",
                        "reactor..",
                        "io.netty..",
                        "jakarta.servlet..",
                        "javax.servlet..",
                        "java.sql..",
                        "javax.sql..",
                        "org.sqlite..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..",
                        "org.junit..",
                        "dev.openhusky.otel..",
                        "dev.openhusky.mcp..",
                        "dev.openhusky.agui..",
                        "dev.openhusky.a2a..",
                        "dev.openhusky.skills..",
                        "dev.openhusky.sandbox..",
                        "dev.openhusky.cluster..",
                        "dev.openhusky.session.jdbc..",
                        "dev.openhusky.session.sqlite..",
                        "dev.openhusky.flow..",
                        "dev.openhusky.devui..",
                        "dev.openhusky.spring..",
                        "dev.openhusky.harness..")
                .check(classes);
    }
}
