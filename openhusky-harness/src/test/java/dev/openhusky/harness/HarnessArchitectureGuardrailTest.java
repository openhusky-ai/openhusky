package dev.openhusky.harness;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring openhusky-harness remains a zero-framework pure JDK 21 module.
 */
class HarnessArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("dev.openhusky.harness");

    @Test
    void harnessMustNeverDependOnFrameworksServletsNettyOrReactor() {
        noClasses()
                .that().resideInAPackage("dev.openhusky.harness..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework..",
                        "jakarta.servlet..",
                        "javax.servlet..",
                        "io.netty..",
                        "reactor..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..")
                .check(classes);
    }
}
