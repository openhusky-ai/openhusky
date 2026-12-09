package dev.openhusky.flow;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring {@code openhusky-flow} remains a standalone
 * pure-JDK 17+ extension depending strictly on {@code openhusky-core} (+ transitive core/ai/session/jackson/slf4j)
 * with zero Spring, Reactor, Netty, Servlet, JPA, JDBC, OpenTelemetry, LangGraph4j, TTL, or sibling imports.
 */
class FlowArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky.flow");

    @Test
    void flowMainMustNeverDependOnFrameworksOtelJdbcServletsOrSiblingModules() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.flow..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "io.opentelemetry..",
                        "org.springframework..",
                        "reactor..",
                        "io.netty..",
                        "jakarta.servlet..",
                        "javax.servlet..",
                        "jakarta.persistence..",
                        "javax.persistence..",
                        "org.hibernate..",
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
                        "dev.openhusky.eval..",
                        "dev.openhusky.devui..",
                        "dev.openhusky.spring..",
                        "dev.openhusky.harness..")
                .check(classes);
    }
}
