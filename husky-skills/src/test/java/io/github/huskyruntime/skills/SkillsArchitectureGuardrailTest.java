package io.github.huskyruntime.skills;

import com.tngtech.archunit.core.domain.JavaCall;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.core.domain.JavaAccess.Predicates.target;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.assignableTo;
import static com.tngtech.archunit.core.domain.properties.HasName.Predicates.name;
import static com.tngtech.archunit.core.domain.properties.HasOwner.Predicates.With.owner;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Automated architecture guardrails ensuring {@code husky-skills} remains a pure JDK 21
 * Control-Plane module with zero framework or process-execution dependencies.
 */
class SkillsArchitectureGuardrailTest {

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("io.github.huskyruntime.skills");

    @Test
    void skillsMustNeverDependOnFrameworksServletsNettyReactorJdbcOrSnakeYaml() {
        noClasses()
                .that().resideInAPackage("io.github.huskyruntime.skills..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework..",
                        "reactor..",
                        "io.netty..",
                        "jakarta.servlet..",
                        "javax.servlet..",
                        "java.sql..",
                        "javax.sql..",
                        "org.sqlite..",
                        "org.yaml.snakeyaml..",
                        "org.bsc.langgraph4j..",
                        "com.alibaba.ttl..")
                .check(classes);
    }

    @Test
    void skillsMustNeverExecuteProcessesDirectly() {
        noClasses()
                .that().resideInAPackage("io.github.huskyruntime.skills..")
                .should().dependOnClassesThat().haveFullyQualifiedName(ProcessBuilder.class.getName())
                .check(classes);

        noClasses()
                .that().resideInAPackage("io.github.huskyruntime.skills..")
                .should().callMethodWhere(
                        JavaCall.Predicates.target(owner(assignableTo(Runtime.class)))
                                .and(target(name("exec"))))
                .check(classes);
    }
}
