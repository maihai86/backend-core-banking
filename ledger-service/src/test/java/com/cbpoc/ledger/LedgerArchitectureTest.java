package com.cbpoc.ledger;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

@AnalyzeClasses(packages = "com.cbpoc.ledger", importOptions = ImportOption.DoNotIncludeTests.class)
class LedgerArchitectureTest {

    @ArchTest
    static final ArchRule onlyPersistenceTouchesLedgerTables =
            noClasses().that().resideOutsideOfPackage("com.cbpoc.ledger.infrastructure.persistence..")
                    .should().dependOnClassesThat()
                    .resideInAPackage("com.cbpoc.ledger.infrastructure.persistence.jooq..")
                    .because("D4: only the ledger persistence layer writes journal_entries / postings / balances");
}
