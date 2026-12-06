package com.portfolio.reconciliation.batch.infrastructure.csv;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.reconciliation.batch.domain.Statement;
import com.portfolio.reconciliation.shared.domain.BusinessException;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class StatementCsvReaderTest {

    private static final String HEADER = "transaction_id,amount,currency";
    private final StatementCsvReader reader = new StatementCsvReader();

    @Test
    void fingerprintsEquivalentStatementsTheSameWay() {
        var first = read(HEADER + "\nTX-2,10.00,CNY\nTX-1,20.0,USD\n");
        var second = read("\uFEFF" + HEADER + "\r\nTX-1,20.00,USD\r\nTX-2,10,CNY\r\n");

        assertThat(first.fingerprint()).isEqualTo(second.fingerprint());
        assertThat(first.entries()).extracting(Statement.Entry::transactionId)
                .containsExactly("TX-1", "TX-2");
        assertThat(first.entries().get(0).amount()).hasToString("20.00");
    }

    @Test
    void distinguishesChangedAmounts() {
        assertThat(read(HEADER + "\nTX-1,10.01,CNY").fingerprint())
                .isNotEqualTo(read(HEADER + "\nTX-1,10.02,CNY").fingerprint());
    }

    @Test
    void acceptsAnEmptyStatementWithAHeader() {
        assertThat(read(HEADER + "\n").entries()).isEmpty();
    }

    @Test
    void rejectsADuplicateTransactionKey() {
        assertThatThrownBy(() -> read(HEADER + "\nTX-1,10,CNY\nTX-1,10,CNY"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("Duplicate transaction ID");
    }

    @Test
    void rejectsInvalidAmountsAndMalformedCsv() {
        for (String row : new String[]{"TX-1,2.001,CNY", "TX-1,-1,CNY", "TX-1,1e3,CNY", "TX-1,\"1.00,CNY"}) {
            assertThatThrownBy(() -> read(HEADER + "\n" + row)).isInstanceOf(BusinessException.class);
        }
    }

    private Statement read(String text) {
        return reader.read(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }
}
