package com.portfolio.reconciliation.shared.infrastructure.persistence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.flywaydb.core.Flyway;

public final class DatabaseMigration {

    private DatabaseMigration() {}

    public static void migrate() throws IOException {
        String url = requiredEnvironment("DB_URL");
        String username = requiredEnvironment("DB_USERNAME");
        String password = Files.readString(Path.of(requiredEnvironment("MIGRATION_PASSWORD_FILE"))).strip();
        if (password.isEmpty()) {
            throw new IllegalStateException("Migration password file is empty");
        }

        Flyway.configure()
                .dataSource(url, username, password)
                .createSchemas(false)
                .cleanDisabled(true)
                .load()
                .migrate();
    }

    private static String requiredEnvironment(String variable) {
        String value = System.getenv(variable);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Set " + variable + " for database migration");
        }
        return value;
    }
}
