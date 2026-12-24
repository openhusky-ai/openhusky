package dev.openhusky.cluster.redis;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails for {@code openhusky-cluster-redis} (RFC-031 §2.1).
 */
class ClusterRedisArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky.cluster.redis");

    @Test
    void clusterRedisMustNeverDependOnFrameworksJdbcServletsOrCompetingClients() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.cluster.redis..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework..",
                        "jakarta.servlet..",
                        "javax.servlet..",
                        "reactor..",
                        "io.netty..",
                        "io.lettuce..",
                        "org.redisson..",
                        "jakarta.persistence..",
                        "javax.persistence..",
                        "org.hibernate..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..",
                        "java.sql..",
                        "javax.sql..",
                        "org.sqlite..",
                        "dev.openhusky.harness..")
                .check(classes);
    }

    @Test
    void clusterJdbcMustStayIsolatedToRedisJdbcSubpackage() {
        noClasses()
                .that().resideInAnyPackage("dev.openhusky.cluster.redis", "dev.openhusky.cluster.redis.agui..")
                .should().dependOnClassesThat().resideInAPackage("dev.openhusky.cluster.jdbc..")
                .check(classes);
    }

    @Test
    void aguiMustStayIsolatedToRedisAguiSubpackage() {
        noClasses()
                .that().resideInAnyPackage("dev.openhusky.cluster.redis", "dev.openhusky.cluster.redis.jdbc..")
                .should().dependOnClassesThat().resideInAPackage("dev.openhusky.agui..")
                .check(classes);
    }
}
