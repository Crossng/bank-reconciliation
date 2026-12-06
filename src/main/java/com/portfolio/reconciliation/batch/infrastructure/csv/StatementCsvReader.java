package com.portfolio.reconciliation.batch.infrastructure.csv;

import com.portfolio.reconciliation.batch.application.StatementReader;
import com.portfolio.reconciliation.batch.domain.Statement;
import com.portfolio.reconciliation.batch.domain.Statement.Entry;
import com.portfolio.reconciliation.shared.domain.BusinessException;
import com.portfolio.reconciliation.shared.domain.BusinessException.Type;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.springframework.stereotype.Component;

@Component
class StatementCsvReader implements StatementReader {

    private static final List<String> HEADER = List.of("transaction_id", "amount", "currency");
    private static final int MAX_ROWS = 20_000;
    private static final Pattern TRANSACTION_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern AMOUNT = Pattern.compile("[0-9]{1,17}(\\.[0-9]{1,2})?");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    @Override
    public Statement read(InputStream input) {
        var entries = new ArrayList<Entry>();
        Set<String> transactionIds = new HashSet<>();
        try (var reader = new PushbackReader(new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder()))) {
            int first = reader.read();
            if (first != -1 && first != '\uFEFF') {
                reader.unread(first);
            }
            try (var csv = CSVParser.parse(reader, CSVFormat.DEFAULT)) {
                var records = csv.iterator();
                if (!records.hasNext() || !records.next().toList().equals(HEADER)) {
                    throw invalid("Expected CSV header: transaction_id,amount,currency");
                }
                while (records.hasNext()) {
                    CSVRecord record = records.next();
                    if (entries.size() == MAX_ROWS) {
                        throw invalid("A statement may contain at most " + MAX_ROWS + " records");
                    }
                    Entry entry = parse(record);
                    if (!transactionIds.add(entry.transactionId())) {
                        throw invalid("Duplicate transaction ID at CSV record " + record.getRecordNumber());
                    }
                    entries.add(entry);
                }
            }
        } catch (IOException | UncheckedIOException exception) {
            throw invalid("Unable to read a valid UTF-8 CSV file");
        }
        return new Statement(entries);
    }

    private static Entry parse(CSVRecord record) {
        if (record.size() == 3
                && TRANSACTION_ID.matcher(record.get(0)).matches()
                && AMOUNT.matcher(record.get(1)).matches()
                && CURRENCY.matcher(record.get(2)).matches()) {
            return new Entry(record.get(0), new BigDecimal(record.get(1)), record.get(2));
        }
        throw invalid("Invalid transaction ID, amount or currency at CSV record " + record.getRecordNumber());
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(Type.INVALID_INPUT, "INVALID_STATEMENT", message);
    }
}
