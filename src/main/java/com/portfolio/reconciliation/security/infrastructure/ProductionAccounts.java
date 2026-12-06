package com.portfolio.reconciliation.security.infrastructure;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

public final class ProductionAccounts {

    private static final Pattern USERNAME = Pattern.compile("[a-z][a-z0-9._-]{1,63}");
    private static final Pattern HASH = Pattern.compile("\\$2[aby]\\$1[01234]\\$[./A-Za-z0-9]{53}");
    private static final Set<String> ROLES = Set.of("OPERATOR", "REVIEWER");
    private static final int MAX_PASSWORD_BYTES = 72;

    private ProductionAccounts() {}

    public static List<UserDetails> load(Path path) throws IOException {
        var names = new HashSet<String>();
        var roles = new HashSet<String>();
        var users = new ArrayList<UserDetails>();
        try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            int line = 0;
            String value;
            while ((value = reader.readLine()) != null) {
                line++;
                String entry = value.strip();
                if (entry.isEmpty() || entry.startsWith("#")) continue;
                String[] fields = entry.split("\\s+");
                if (fields.length != 3 || !USERNAME.matcher(fields[0]).matches() || !ROLES.contains(fields[1])
                        || !HASH.matcher(fields[2]).matches() || !names.add(fields[0])) {
                    throw new IllegalArgumentException("Invalid or duplicate production account on line " + line);
                }
                roles.add(fields[1]);
                users.add(User.withUsername(fields[0]).password(fields[2]).roles(fields[1]).build());
            }
        }
        if (!roles.equals(ROLES)) {
            throw new IllegalArgumentException("Configure at least one account for each production role");
        }
        return List.copyOf(users);
    }

    public static PasswordEncoder passwordEncoder() {
        return new PasswordEncoder() {
            private final BCryptPasswordEncoder delegate =
                    new BCryptPasswordEncoder(BCryptPasswordEncoder.BCryptVersion.$2B, 12);

            @Override
            public String encode(CharSequence rawPassword) {
                return delegate.encode(rawPassword);
            }

            @Override
            public boolean matches(CharSequence rawPassword, String encodedPassword) {
                return rawPassword != null && rawPassword.toString().getBytes(StandardCharsets.UTF_8).length <= MAX_PASSWORD_BYTES
                        && delegate.matches(rawPassword, encodedPassword);
            }
        };
    }

    public static void printPasswordHash() throws IOException {
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String password = input.readLine();
        if (password == null || password.isBlank() || password.length() < 14
                || password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new IllegalArgumentException("Use a nonblank password of at least 14 characters and at most 72 UTF-8 bytes");
        }
        System.out.println(passwordEncoder().encode(password));
    }
}
