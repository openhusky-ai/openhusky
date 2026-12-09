package dev.openhusky.devui;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring {@code openhusky-devui} remains a pure JDK 17+
 * publishable module with zero Spring/Servlet/Reactor/Netty/JDBC/OTel/Harness/Sandbox/sibling leakage,
 * strict {@code openhusky-eval} isolation inside {@link DevUiEvalExporter}, and transport-agnostic
 * core service/inspector classes.
 */
class DevUiArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky.devui");

    @Test
    void devUiMainMustNeverDependOnFrameworksOtelJdbcServletsOrForbiddenSiblingModules() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.devui..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework..",
                        "jakarta.servlet..",
                        "javax.servlet..",
                        "reactor..",
                        "io.netty..",
                        "jakarta.persistence..",
                        "javax.persistence..",
                        "org.hibernate..",
                        "java.sql..",
                        "javax.sql..",
                        "org.sqlite..",
                        "io.opentelemetry..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..",
                        "org.junit..",
                        "dev.openhusky.harness..",
                        "dev.openhusky.sandbox..",
                        "dev.openhusky.session.sqlite..",
                        "dev.openhusky.session.jdbc..",
                        "dev.openhusky.cluster..",
                        "dev.openhusky.otel..",
                        "dev.openhusky.mcp..",
                        "dev.openhusky.a2a..",
                        "dev.openhusky.skills..",
                        "dev.openhusky.flow..",
                        "dev.openhusky.spring..")
                .check(classes);
    }

    @Test
    void optionalOpenHuskyEvalMustBeContainedStrictlyInsideDevUiEvalExporter() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.devui..")
                .and().haveNameNotMatching("dev\\.openhusky\\.devui\\.DevUiEvalExporter(\\$.*)?")
                .and().haveNameNotMatching("dev\\.openhusky\\.devui\\.DevUiEvalExportBridge(\\$.*)?")
                .should().dependOnClassesThat().resideInAnyPackage("dev.openhusky.eval..")
                .check(classes);
    }

    @Test
    void transportAgnosticCoreMustNeverDependOnJdkHttpServer() {
        noClasses()
                .that().haveNameMatching("dev\\.openhusky\\.devui\\.(DevUiApiService|DevUiSessionInspector|DevUiStaticAssets|DevUiDtos)(\\$.*)?")
                .should().dependOnClassesThat().resideInAnyPackage("com.sun.net.httpserver..")
                .check(classes);
    }
}
