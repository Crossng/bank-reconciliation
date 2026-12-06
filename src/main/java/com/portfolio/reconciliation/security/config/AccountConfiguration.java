package com.portfolio.reconciliation.security.config;

import com.portfolio.reconciliation.security.infrastructure.ProductionAccounts;
import java.io.IOException;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;

@Configuration
class AccountConfiguration {

    @Bean
    PasswordEncoder passwordEncoder() {
        return ProductionAccounts.passwordEncoder();
    }

    @Bean
    @Profile("!production")
    UserDetailsService demoUsers(
            @Value("${reconciliation.security.operator-password}") String operatorPassword,
            @Value("${reconciliation.security.reviewer-password}") String reviewerPassword,
            PasswordEncoder encoder) {
        if (operatorPassword.isBlank() || reviewerPassword.isBlank() || operatorPassword.equals(reviewerPassword)) {
            throw new IllegalArgumentException("Configure distinct, nonblank passwords for the two demo roles");
        }
        return new InMemoryUserDetailsManager(
                User.withUsername("operator").password(encoder.encode(operatorPassword)).roles("OPERATOR").build(),
                User.withUsername("reviewer").password(encoder.encode(reviewerPassword)).roles("REVIEWER").build());
    }

    @Bean
    @Profile("production")
    UserDetailsService productionUsers(@Value("${reconciliation.security.accounts-file}") Path path) throws IOException {
        return new InMemoryUserDetailsManager(ProductionAccounts.load(path));
    }
}
