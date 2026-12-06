package com.portfolio.reconciliation.shared.infrastructure.health;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

@Component("databaseReadiness")
class DatabaseReadinessIndicator implements HealthIndicator {

    private static final int PING_TIMEOUT_SECONDS = 1;

    private final DataSource dataSource;

    DatabaseReadinessIndicator(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public Health health() {
        try (Connection connection = dataSource.getConnection()) {
            return connection.isValid(PING_TIMEOUT_SECONDS) ? Health.up().build() : Health.down().build();
        } catch (SQLException exception) {
            return Health.down().build();
        }
    }
}
