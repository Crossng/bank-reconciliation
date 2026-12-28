package com.portfolio.reconciliation.batch.domain;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HashMap;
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

    public Differences compareWith(List<Entry> original) {
        var remaining = new HashMap<String, Entry>();
        for (Entry entry : original) {
            remaining.put(entry.transactionId(), entry);
        }
        int added = 0;
        int changed = 0;
        for (Entry entry : entries) {
            Entry previous = remaining.remove(entry.transactionId());
            if (previous == null) {
                added++;
            } else if (!entry.equals(previous)) {
                changed++;
            }
        }
        return new Differences(added, remaining.size(), changed);
    }

    public record Differences(int added, int missing, int changed) {}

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
