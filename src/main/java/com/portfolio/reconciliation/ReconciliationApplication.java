package com.portfolio.reconciliation;

import com.portfolio.reconciliation.security.infrastructure.ProductionAccounts;
import com.portfolio.reconciliation.shared.infrastructure.persistence.DatabaseMigration;
import java.io.IOException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ReconciliationApplication {

    public static void main(String[] args) throws IOException {
        if (args.length == 1 && args[0].equals("--hash-password")) {
            ProductionAccounts.printPasswordHash();
            return;
        }
        if (args.length == 1 && args[0].equals("--migrate-only")) {
            DatabaseMigration.migrate();
            return;
        }
        SpringApplication.run(ReconciliationApplication.class, args);
    }
}
