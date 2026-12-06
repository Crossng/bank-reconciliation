package com.portfolio.reconciliation.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

class PackageArchitectureTest {

    private static final String ROOT = "com.portfolio.reconciliation";
    private static final JavaClasses PRODUCTION = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(ROOT);

    @Test
    void domainModelsHaveNoFrameworkOrAdapterDependencies() {
        classes().that().resideInAPackage(ROOT + "..domain..")
                .should().onlyDependOnClassesThat().resideInAnyPackage("java..", ROOT + "..domain..")
                .check(PRODUCTION);
    }

    @Test
    void applicationDependsOnPortsNotWebOrPersistenceAdapters() {
        noClasses().that().resideInAPackage(ROOT + "..application..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        ROOT + "..api..", ROOT + "..infrastructure..",
                        "org.apache.ibatis..", "org.springframework.http..", "org.springframework.web..")
                .check(PRODUCTION);
    }

    @Test
    void businessModulesDoNotReferenceEachOthersJavaImplementation() {
        noClasses().that().resideInAPackage(ROOT + ".batch..")
                .should().dependOnClassesThat().resideInAPackage(ROOT + ".discrepancy..")
                .check(PRODUCTION);
        noClasses().that().resideInAPackage(ROOT + ".discrepancy..")
                .should().dependOnClassesThat().resideInAPackage(ROOT + ".batch..")
                .check(PRODUCTION);
    }
}
