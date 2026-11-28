package io.github.huskyruntime.studio;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring husky-studio remains a zero-framework pure JDK 21 module.
 */
class StudioArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("io.github.huskyruntime.studio");

    @Test
    void studioMustNeverDependOnFrameworksServletsNettyOrReactor() {
        noClasses()
                .that().resideInAPackage("io.github.huskyruntime.studio..")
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
