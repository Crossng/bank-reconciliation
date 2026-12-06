package com.portfolio.reconciliation.batch.domain;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

public final class Statement {

    private final List<Entry> entries;
    private final String fingerprint;

    public Statement(List<Entry> entries) {
        this.entries = entries.stream().sorted(Comparator.comparing(Entry::transactionId)).toList();
        this.fingerprint = calculateFingerprint(this.entries);
    }

    public List<Entry> entries() {
        return entries;
    }

    public String fingerprint() {
        return fingerprint;
    }

    private static String calculateFingerprint(List<Entry> entries) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (Entry entry : entries) {
                String line = entry.transactionId() + "," + entry.amount().toPlainString() + "," + entry.currency() + "\n";
                digest.update(line.getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    public record Entry(String transactionId, BigDecimal amount, String currency) {
        public Entry {
            amount = amount.setScale(2);
        }
    }
}
