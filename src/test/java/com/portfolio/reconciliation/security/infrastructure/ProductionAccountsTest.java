package com.portfolio.reconciliation.security.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.core.userdetails.UserDetails;

class ProductionAccountsTest {

    private static final String HASH_PLACEHOLDER = "$2b$12$" + ".".repeat(53);

    @TempDir
    private Path directory;

    @Test
    void assignsOneRoleToEachNamedAccount() throws IOException {
        var config = write("alice OPERATOR " + HASH_PLACEHOLDER + "\n"
                + "bob REVIEWER " + HASH_PLACEHOLDER + "\n");
        var users = ProductionAccounts.load(config);

        assertThat(users).extracting(UserDetails::getUsername).containsExactly("alice", "bob");
        assertThat(users.get(0).getAuthorities()).extracting("authority").containsExactly("ROLE_OPERATOR");
        assertThat(users.get(1).getAuthorities()).extracting("authority").containsExactly("ROLE_REVIEWER");
    }

    @Test
    void rejectsDuplicateIdentitiesAcrossRoles() throws IOException {
        var config = write("alice OPERATOR " + HASH_PLACEHOLDER + "\n"
                + "alice REVIEWER " + HASH_PLACEHOLDER + "\n");
        assertThatThrownBy(() -> ProductionAccounts.load(config)).hasMessageContaining("duplicate");
    }

    @Test
    void rejectsPlaintextCredentialsAndMissingReviewer() throws IOException {
        var plaintext = write("alice OPERATOR synthetic-plaintext-password\n");
        assertThatThrownBy(() -> ProductionAccounts.load(plaintext))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("synthetic-plaintext-password");
        var singleRole = write("alice OPERATOR " + HASH_PLACEHOLDER);
        assertThatThrownBy(() -> ProductionAccounts.load(singleRole)).hasMessageContaining("each production role");
    }

    @Test
    void rejectsPasswordsBeyondBcryptByteLimit() {
        var encoder = ProductionAccounts.passwordEncoder();
        assertThat(encoder.matches("密".repeat(25), HASH_PLACEHOLDER)).isFalse();
    }

    private Path write(String contents) throws IOException {
        return Files.writeString(directory.resolve("accounts"), contents);
    }
}
