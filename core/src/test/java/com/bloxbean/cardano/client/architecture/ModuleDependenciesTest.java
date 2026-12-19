package com.bloxbean.cardano.client.architecture;

import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.util.CostModelUtil;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

class ModuleDependenciesTest {
    @Test
    void transactionSpecDoesNotDependOnCore() {
        JavaClasses transactionSpecClasses = importModuleClasses(Transaction.class);
        JavaClasses coreClasses = importModuleClasses(CostModelUtil.class);

        noClasses().should().dependOnClassesThat(
                        describe("belong to :core", target -> coreClasses.contain(target.getName())))
                .because(":core already depends on :transaction-spec")
                .check(transactionSpecClasses);
    }

    private static JavaClasses importModuleClasses(Class<?> anchor) {
        // The modules share Java packages, so use each anchor's compiled output to identify its classes.
        JavaClasses classes = new ClassFileImporter().importUrl(anchor.getProtectionDomain().getCodeSource().getLocation());
        assertThat(classes.contain(anchor.getName())).as("imported classes include %s", anchor.getName()).isTrue();
        return classes;
    }
}
