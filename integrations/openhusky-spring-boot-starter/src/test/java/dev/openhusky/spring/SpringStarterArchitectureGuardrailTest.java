package dev.openhusky.spring;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails for {@code openhusky-spring-boot-starter}.
 */
class SpringStarterArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky");

    @Test
    void springStarterMustNeverDependOnReactorNettySpringAiLangGraphTtlOrHarness() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.spring..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "reactor..",
                        "io.netty..",
                        "org.springframework.ai..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..",
                        "dev.openhusky.harness..",
                        "dev.openhusky.examples..",
                        "dev.openhusky.sandbox..",
                        "dev.openhusky.eval..",
                        "dev.openhusky.flow..")
                .check(classes);
    }

    @Test
    void coreAndProtocolModulesMustNeverDependOnSpringOrSpringStarter() {
        noClasses()
                .that().resideInAnyPackage(
                        "dev.openhusky.ai..",
                        "dev.openhusky.session..",
                        "dev.openhusky.core..",
                        "dev.openhusky.otel..",
                        "dev.openhusky.mcp..",
                        "dev.openhusky.agui..",
                        "dev.openhusky.a2a..",
                        "dev.openhusky.skills..",
                        "dev.openhusky.sandbox..",
                        "dev.openhusky.cluster..",
                        "dev.openhusky.eval..",
                        "dev.openhusky.flow..",
                        "dev.openhusky.devui..",
                        "dev.openhusky.harness..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.openhusky.spring..",
                        "org.springframework..")
                .check(classes);
    }

    @Test
    void openHuskyPropertiesMustNotReferenceOptionalIntegrationTypes() {
        noClasses()
                .that().haveNameMatching("dev\\.openhusky\\.spring\\.OpenHuskyProperties(\\$.*)?")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.openhusky.agui..",
                        "dev.openhusky.a2a..",
                        "dev.openhusky.otel..",
                        "dev.openhusky.mcp..",
                        "dev.openhusky.skills..",
                        "dev.openhusky.sandbox..",
                        "dev.openhusky.eval..",
                        "dev.openhusky.flow..",
                        "dev.openhusky.devui..",
                        "io.micrometer..",
                        "dev.openhusky.session.sqlite..",
                        "dev.openhusky.session.jdbc..",
                        "dev.openhusky.cluster.jdbc..",
                        "dev.openhusky.cluster.redis..",
                        "redis.clients..",
                        "io.opentelemetry..",
                        "jakarta.servlet..",
                        "javax.servlet..",
                        "org.springframework.web..")
                .check(classes);
    }

    @Test
    void redisTypesMustBeIsolatedToOpenHuskyRedisClusterAutoConfiguration() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.spring..")
                .and().haveNameNotMatching(
                        "dev\\.openhusky\\.spring\\.OpenHuskyRedisClusterAutoConfiguration(\\$.*)?")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.openhusky.cluster.redis..",
                        "redis.clients..")
                .check(classes);
    }
}
