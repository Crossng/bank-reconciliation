package com.portfolio.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(properties = {
        "spring.datasource.url=${IT_DB_URL}",
        "spring.datasource.username=${IT_DB_USERNAME}",
        "spring.datasource.password=${IT_DB_PASSWORD}",
        "reconciliation.security.operator-password=test-operator-password",
        "reconciliation.security.reviewer-password=test-reviewer-password"
})
@AutoConfigureMockMvc
class ReconciliationIT {

    private static final String HEADER = "transaction_id,amount,currency\n";
    private static final String INTERNAL = HEADER
            + "MATCH,100.00,CNY\nINTERNAL,40.00,CNY\nAMOUNT,50.00,CNY\nCURRENCY,60.00,CNY\n";
    private static final String CHANNEL = HEADER
            + "MATCH,100,CNY\nCHANNEL,70.00,CNY\nAMOUNT,49.99,CNY\nCURRENCY,60.00,USD\n";
    private static final String OPERATOR = basic("operator:test-operator-password");
    private static final String REVIEWER = basic("reviewer:test-reviewer-password");

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private JdbcTemplate database;

    @Test
    void healthProbesReportHealthyApplicationAndDatabaseWithoutLogin() throws Exception {
        mvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
        mvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
        mvc.perform(head("/actuator/health/readiness")).andExpect(status().isOk());
    }

    @Test
    void repeatedStatementIsIdempotentAndChangedStatementIsRejected() throws Exception {
        LocalDate date = newTestDate();
        mvc.perform(upload(date, "INTERNAL", INTERNAL))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.duplicate").value(false));
        mvc.perform(upload(date, "INTERNAL", INTERNAL.replace("100.00", "100").replace("\n", "\r\n")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.duplicate").value(true));
        mvc.perform(upload(date, "INTERNAL", INTERNAL.replace("100.00", "100.01")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STATEMENT_CONFLICT"));
        assertThat(count("statement_import", date)).isEqualTo(1);
        assertThat(count("statement_entry", date)).isEqualTo(4);
        mvc.perform(authorized(post("/api/batches/{date}/run", date), OPERATOR))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("STATEMENTS_INCOMPLETE"));
    }

    @Test
    void conflictingUploadComparesOnlyTheSelectedSourceAndKeepsTheReviewedBatch() throws Exception {
        LocalDate date = newTestDate();
        importBoth(date);
        mvc.perform(authorized(post("/api/batches/{date}/run", date), OPERATOR))
                .andExpect(jsonPath("$.differenceCount").value(4));
        long id = amountDiscrepancyId(date);
        mvc.perform(action("submit", id, OPERATOR)).andExpect(status().isOk());
        mvc.perform(action("review", id, REVIEWER)).andExpect(status().isOk());

        // A changed amount and currency on the same transaction count as a single change.
        String changed = HEADER + "CURRENCY,60.00,CNY\nAMOUNT,50.00,USD\nMATCH,100.0,CNY\nchannel,70.00,CNY\n";
        mvc.perform(upload(date, "CHANNEL", changed))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STATEMENT_CONFLICT"))
                .andExpect(jsonPath("$.differences.added").value(1))
                .andExpect(jsonPath("$.differences.missing").value(1))
                .andExpect(jsonPath("$.differences.changed").value(2));
        mvc.perform(upload(date, "CHANNEL", CHANNEL))
                .andExpect(status().isOk()).andExpect(jsonPath("$.duplicate").value(true));
        assertThat(database.queryForObject("""
                SELECT amount FROM statement_entry
                WHERE business_date = ? AND source = 'CHANNEL' AND transaction_id = 'AMOUNT'
                """, java.math.BigDecimal.class, date)).isEqualByComparingTo("49.99");
        mvc.perform(get("/api/discrepancies/{id}", id).header(HttpHeaders.AUTHORIZATION, REVIEWER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.discrepancy.status").value("CLOSED"))
                .andExpect(jsonPath("$.audit.length()").value(2));
    }

    @Test
    void concurrentDifferentUploadsKeepOnlyOneOriginalAndReportTheConflict() throws Exception {
        LocalDate date = newTestDate();
        String empty = HEADER;
        assertThat(parallelRequests(upload(date, "INTERNAL", empty), upload(date, "INTERNAL", INTERNAL)))
                .containsExactlyInAnyOrder(201, 409);
        assertThat(count("statement_import", date)).isEqualTo(1);
        int savedRows = count("statement_entry", date);
        assertThat(savedRows).isIn(0, 4);
        mvc.perform(upload(date, "INTERNAL", savedRows == 0 ? INTERNAL : empty))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.differences.added").value(4 - savedRows))
                .andExpect(jsonPath("$.differences.missing").value(savedRows))
                .andExpect(jsonPath("$.differences.changed").value(0));
        mvc.perform(upload(date, "INTERNAL", savedRows == 0 ? empty : INTERNAL))
                .andExpect(status().isOk()).andExpect(jsonPath("$.duplicate").value(true));
    }

    @Test
    void failedImportRollsBackEarlierChunksAndCanBeUploadedAgain() throws Exception {
        LocalDate date = newTestDate();
        var csv = new StringBuilder(HEADER);
        // The last record sorts into the second database insert.
        for (int transaction = 1000; transaction <= 1500; transaction++) {
            csv.append("TX-").append(transaction).append(",1.00,CNY\n");
        }
        String statement = csv.toString();
        database.execute("""
                CREATE TRIGGER it_fail_statement_entry BEFORE INSERT ON statement_entry
                FOR EACH ROW BEGIN
                    IF NEW.business_date = '%s' AND NEW.transaction_id = 'TX-1500' THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Integration test import failure';
                    END IF;
                END
                """.formatted(date));
        try {
            assertThatThrownBy(() -> mvc.perform(upload(date, "INTERNAL", statement)))
                    .hasRootCauseMessage("Integration test import failure");
            assertThat(count("reconciliation_batch", date)).isZero();
            assertThat(count("statement_import", date)).isZero();
            assertThat(count("statement_entry", date)).isZero();
        } finally {
            database.execute("DROP TRIGGER it_fail_statement_entry");
        }

        mvc.perform(upload(date, "INTERNAL", statement)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.statement.rowCount").value(501));
        assertThat(count("statement_entry", date)).isEqualTo(501);
    }

    @Test
    void databaseFailureRollsBackPartialOutputAndRunCanBeRetried() throws Exception {
        LocalDate date = newTestDate();
        importBoth(date);
        database.execute("""
                CREATE TRIGGER it_fail_completed_batch BEFORE UPDATE ON reconciliation_batch
                FOR EACH ROW BEGIN
                    IF NEW.business_date = '%s' AND NEW.status = 'SUCCEEDED' THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Integration test write failure';
                    END IF;
                END
                """.formatted(date));
        try {
            mvc.perform(authorized(post("/api/batches/{date}/run", date), OPERATOR))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FAILED"))
                    .andExpect(jsonPath("$.attemptCount").value(1));
            assertThat(count("discrepancy", date)).isZero();
            assertThat(count("statement_entry", date)).isEqualTo(8);
        } finally {
            database.execute("DROP TRIGGER it_fail_completed_batch");
        }

        mvc.perform(authorized(post("/api/batches/{date}/run", date), OPERATOR))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.attemptCount").value(2)).andExpect(jsonPath("$.differenceCount").value(4));
        mvc.perform(authorized(post("/api/batches/{date}/run", date), OPERATOR))
                .andExpect(status().isOk()).andExpect(jsonPath("$.attemptCount").value(2));
        assertThat(count("discrepancy", date)).isEqualTo(4);
    }

    @Test
    void reconciliationClassifiesDifferencesAndSeparateActorsCloseCaseWithAudit() throws Exception {
        LocalDate date = newTestDate();
        importBoth(date);
        mvc.perform(authorized(post("/api/batches/{date}/run", date), OPERATOR)).andExpect(status().isOk());
        mvc.perform(get("/api/batches/{date}/discrepancies", date).param("limit", "2")
                        .header(HttpHeaders.AUTHORIZATION, REVIEWER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.nextAfterId").isNumber());
        var kinds = database.queryForList("SELECT kind FROM discrepancy WHERE business_date = ?", String.class, date);
        assertThat(kinds).containsExactlyInAnyOrder("AMOUNT_MISMATCH", "CURRENCY_MISMATCH", "INTERNAL_ONLY", "CHANNEL_ONLY");
        long id = amountDiscrepancyId(date);

        mvc.perform(action("review", id, REVIEWER)).andExpect(status().isConflict());
        mvc.perform(action("submit", id, REVIEWER)).andExpect(status().isForbidden());
        mvc.perform(action("submit", id, OPERATOR)).andExpect(status().isOk())
                .andExpect(jsonPath("$.discrepancy.status").value("IN_REVIEW"))
                .andExpect(jsonPath("$.discrepancy.channelAmount").value(49.99));
        mvc.perform(action("review", id, OPERATOR)).andExpect(status().isForbidden());
        mvc.perform(action("review", id, REVIEWER)).andExpect(status().isOk())
                .andExpect(jsonPath("$.discrepancy.status").value("CLOSED"));
        mvc.perform(action("review", id, REVIEWER)).andExpect(status().isConflict());
        mvc.perform(get("/api/discrepancies/{id}", id).header(HttpHeaders.AUTHORIZATION, OPERATOR))
                .andExpect(status().isOk()).andExpect(jsonPath("$.audit.length()").value(2))
                .andExpect(jsonPath("$.audit[0].actor").value("operator"))
                .andExpect(jsonPath("$.audit[0].fromStatus").value("OPEN"))
                .andExpect(jsonPath("$.audit[0].toStatus").value("IN_REVIEW"))
                .andExpect(jsonPath("$.audit[0].note").value("Checked against source statement"))
                .andExpect(jsonPath("$.audit[0].occurredAt").isString())
                .andExpect(jsonPath("$.audit[1].actor").value("reviewer"))
                .andExpect(jsonPath("$.audit[1].fromStatus").value("IN_REVIEW"))
                .andExpect(jsonPath("$.audit[1].toStatus").value("CLOSED"));
    }

    @Test
    void reviewRemainsPendingWhenAuditCannotBeWritten() throws Exception {
        LocalDate date = newTestDate();
        importBoth(date);
        mvc.perform(authorized(post("/api/batches/{date}/run", date), OPERATOR)).andExpect(status().isOk());
        long id = amountDiscrepancyId(date);
        mvc.perform(action("submit", id, OPERATOR)).andExpect(status().isOk());
        database.execute("""
                CREATE TRIGGER it_fail_review_audit BEFORE INSERT ON discrepancy_audit
                FOR EACH ROW BEGIN
                    IF NEW.discrepancy_id = %d AND NEW.to_status = 'CLOSED' THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Integration test audit failure';
                    END IF;
                END
                """.formatted(id));
        try {
            assertThatThrownBy(() -> mvc.perform(action("review", id, REVIEWER)))
                    .hasRootCauseMessage("Integration test audit failure");
            mvc.perform(get("/api/discrepancies/{id}", id).header(HttpHeaders.AUTHORIZATION, REVIEWER))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.discrepancy.status").value("IN_REVIEW"))
                    .andExpect(jsonPath("$.audit.length()").value(1));
        } finally {
            database.execute("DROP TRIGGER it_fail_review_audit");
        }

        mvc.perform(action("review", id, REVIEWER)).andExpect(status().isOk())
                .andExpect(jsonPath("$.discrepancy.status").value("CLOSED"))
                .andExpect(jsonPath("$.audit.length()").value(2));
    }

    @Test
    void simultaneousImportsAndRunsDoNotDuplicateResults() throws Exception {
        LocalDate date = newTestDate();
        var firstUpload = upload(date, "INTERNAL", INTERNAL);
        var secondUpload = upload(date, "INTERNAL", INTERNAL);
        assertThat(parallelRequests(firstUpload, secondUpload)).containsExactlyInAnyOrder(200, 201);
        mvc.perform(upload(date, "CHANNEL", CHANNEL)).andExpect(status().isCreated());

        var firstRun = authorized(post("/api/batches/{date}/run", date), OPERATOR);
        var secondRun = authorized(post("/api/batches/{date}/run", date), OPERATOR);
        assertThat(parallelRequests(firstRun, secondRun)).containsExactly(200, 200);
        assertThat(count("discrepancy", date)).isEqualTo(4);
        mvc.perform(get("/api/batches/{date}", date).header(HttpHeaders.AUTHORIZATION, OPERATOR))
                .andExpect(status().isOk()).andExpect(jsonPath("$.batch.attemptCount").value(1));
    }

    @Test
    void historyAndFilteredExportKeepFinancialPrecision() throws Exception {
        LocalDate date = newTestDate();
        String internal = HEADER + "-REF,99999999999999999.99,CNY\n";
        String channel = HEADER + "-REF,99999999999999999.98,CNY\n";
        mvc.perform(upload(date, "INTERNAL", internal)).andExpect(status().isCreated());
        mvc.perform(upload(date, "CHANNEL", channel)).andExpect(status().isCreated());
        mvc.perform(authorized(post("/api/batches/{date}/run", date), OPERATOR))
                .andExpect(status().isOk()).andExpect(jsonPath("$.differenceCount").value(1));

        mvc.perform(get("/api/batches").param("before", date.plusDays(1).toString()).param("limit", "1")
                        .header(HttpHeaders.AUTHORIZATION, REVIEWER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].businessDate").value(date.toString()));
        mvc.perform(get("/api/batches/{date}/discrepancies", date).param("kind", "AMOUNT_MISMATCH")
                        .param("status", "OPEN").param("transactionId", "-REF")
                        .header(HttpHeaders.AUTHORIZATION, REVIEWER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].internalAmountText").value("99999999999999999.99"));
        mvc.perform(get("/api/batches/{date}/discrepancies", date).param("status", "CLOSED")
                        .header(HttpHeaders.AUTHORIZATION, REVIEWER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get("/api/batches/{date}/discrepancies/export", date).param("transactionId", "-REF")
                        .header(HttpHeaders.AUTHORIZATION, REVIEWER))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"discrepancies-" + date + ".csv\""))
                .andExpect(content().string(org.hamcrest.Matchers.containsString(
                        "'-REF,AMOUNT_MISMATCH,99999999999999999.99,CNY,99999999999999999.98,CNY,OPEN")));
    }

    @Test
    void reviewerReturnsCaseAndOperatorCanResubmitWithHistory() throws Exception {
        LocalDate date = newTestDate();
        importBoth(date);
        mvc.perform(authorized(post("/api/batches/{date}/run", date), OPERATOR)).andExpect(status().isOk());
        long id = amountDiscrepancyId(date);
        mvc.perform(action("submit", id, OPERATOR)).andExpect(status().isOk());
        mvc.perform(action("return", id, OPERATOR)).andExpect(status().isForbidden());
        mvc.perform(action("return", id, REVIEWER)).andExpect(status().isOk())
                .andExpect(jsonPath("$.discrepancy.status").value("OPEN"))
                .andExpect(jsonPath("$.discrepancy.submittedBy").isEmpty())
                .andExpect(jsonPath("$.audit[1].fromStatus").value("IN_REVIEW"))
                .andExpect(jsonPath("$.audit[1].toStatus").value("OPEN"));
        mvc.perform(action("return", id, REVIEWER)).andExpect(status().isConflict());
        mvc.perform(action("submit", id, OPERATOR)).andExpect(status().isOk());
        mvc.perform(action("review", id, REVIEWER)).andExpect(status().isOk())
                .andExpect(jsonPath("$.discrepancy.status").value("CLOSED"))
                .andExpect(jsonPath("$.audit.length()").value(4));
    }

    @Test
    void inboxPagesByBusinessDateThenIdEvenWhenNewerBatchWasCreatedFirst() throws Exception {
        LocalDate older = newTestDate();
        LocalDate newer = older.plusDays(1);
        for (LocalDate date : List.of(newer, older)) {
            importBoth(date);
            mvc.perform(authorized(post("/api/batches/{date}/run", date), OPERATOR)).andExpect(status().isOk());
        }

        var first = mvc.perform(inbox(older, 1, OPERATOR).param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].businessDate").value(older.toString()))
                .andExpect(jsonPath("$.nextCursor.businessDate").value(older.toString()))
                .andReturn().getResponse();
        long cursorId = json.readTree(first.getContentAsString()).get("nextCursor").get("id").asLong();
        var page = mvc.perform(inbox(older, cursorId, OPERATOR).param("limit", "4"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].businessDate").value(older.toString()))
                .andExpect(jsonPath("$.items[2].businessDate").value(older.toString()))
                .andExpect(jsonPath("$.items[3].businessDate").value(newer.toString()))
                .andExpect(jsonPath("$.nextCursor.businessDate").value(newer.toString()))
                .andReturn().getResponse();
        assertThat(json.readTree(page.getContentAsString()).get("items").get(0).get("id").asLong())
                .isGreaterThan(cursorId);

        mvc.perform(get("/api/discrepancies/inbox").param("afterDate", older.toString())
                        .header(HttpHeaders.AUTHORIZATION, OPERATOR))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_INBOX_CURSOR"));
        mvc.perform(inbox(older, 0, OPERATOR)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/discrepancies/inbox")).andExpect(status().isUnauthorized());
    }

    @Test
    void inboxFollowsRoleAndStateAsCaseMovesThroughTheWorkflow() throws Exception {
        LocalDate date = newTestDate();
        importBoth(date);
        mvc.perform(authorized(post("/api/batches/{date}/run", date), OPERATOR)).andExpect(status().isOk());
        long id = amountDiscrepancyId(date);
        String itemStatus = "$.items[?(@.id == " + id + ")].status";
        LocalDate before = date.minusDays(1);

        mvc.perform(inbox(before, 1, OPERATOR)).andExpect(jsonPath(itemStatus).value(contains("OPEN")));
        mvc.perform(inbox(before, 1, REVIEWER)).andExpect(jsonPath(itemStatus).isEmpty());
        mvc.perform(action("submit", id, OPERATOR)).andExpect(status().isOk());
        mvc.perform(inbox(before, 1, OPERATOR)).andExpect(jsonPath(itemStatus).isEmpty());
        mvc.perform(inbox(before, 1, REVIEWER)).andExpect(jsonPath(itemStatus).value(contains("IN_REVIEW")));
        mvc.perform(action("return", id, REVIEWER)).andExpect(status().isOk());
        mvc.perform(inbox(before, 1, REVIEWER)).andExpect(jsonPath(itemStatus).isEmpty());
        mvc.perform(inbox(before, 1, OPERATOR)).andExpect(jsonPath(itemStatus).value(contains("OPEN")));
        mvc.perform(action("submit", id, OPERATOR)).andExpect(status().isOk());
        mvc.perform(action("review", id, REVIEWER)).andExpect(status().isOk());
        mvc.perform(inbox(before, 1, OPERATOR)).andExpect(jsonPath(itemStatus).isEmpty());
        mvc.perform(inbox(before, 1, REVIEWER)).andExpect(jsonPath(itemStatus).isEmpty());
    }

    @Test
    void workbenchAssetsArePublicButSessionRequiresAuthentication() throws Exception {
        mvc.perform(get("/index.html")).andExpect(status().isOk());
        mvc.perform(get("/assets/console.js")).andExpect(status().isOk());
        mvc.perform(get("/samples/internal.csv")).andExpect(status().isOk());
        mvc.perform(get("/api/session")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/session").header(HttpHeaders.AUTHORIZATION, REVIEWER))
                .andExpect(status().isOk()).andExpect(jsonPath("$.username").value("reviewer"))
                .andExpect(jsonPath("$.role").value("REVIEWER"));
    }

    @Test
    void summaryExposesStatusCountsAndExactMultiCurrencyExposure() throws Exception {
        LocalDate date = newTestDate();
        importBoth(date);
        mvc.perform(authorized(post("/api/batches/{date}/run", date), OPERATOR)).andExpect(status().isOk());

        mvc.perform(get("/api/batches/{date}/discrepancies/summary", date)
                        .header(HttpHeaders.AUTHORIZATION, REVIEWER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCount").value(4))
                .andExpect(jsonPath("$.openCount").value(4))
                .andExpect(jsonPath("$.inReviewCount").value(0))
                .andExpect(jsonPath("$.closedCount").value(0))
                .andExpect(jsonPath("$.resolved").value(false))
                .andExpect(jsonPath("$.currencies.length()").value(2))
                .andExpect(jsonPath("$.currencies[0].currency").value("CNY"))
                .andExpect(jsonPath("$.currencies[0].internalTotalText").value("150.00"))
                .andExpect(jsonPath("$.currencies[0].channelTotalText").value("119.99"))
                .andExpect(jsonPath("$.currencies[0].netDifferenceText").value("30.01"))
                .andExpect(jsonPath("$.currencies[1].currency").value("USD"))
                .andExpect(jsonPath("$.currencies[1].internalTotalText").value("0.00"))
                .andExpect(jsonPath("$.currencies[1].channelTotalText").value("60.00"))
                .andExpect(jsonPath("$.currencies[1].netDifferenceText").value("-60.00"));
    }

    @Test
    void bulkWorkflowIsAtomicAndSupportsFilteredInboxAndBatchStatusQuery() throws Exception {
        LocalDate date = newTestDate();
        importBoth(date);
        mvc.perform(authorized(post("/api/batches/{date}/run", date), OPERATOR)).andExpect(status().isOk());
        List<Long> ids = database.queryForList(
                "SELECT id FROM discrepancy WHERE business_date = ? ORDER BY id", Long.class, date);
        assertThat(ids).hasSize(4);

        mvc.perform(get("/api/discrepancies/inbox/count").header(HttpHeaders.AUTHORIZATION, OPERATOR))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").isNumber());
        mvc.perform(get("/api/discrepancies/inbox")
                        .param("businessDate", date.toString())
                        .param("kind", "AMOUNT_MISMATCH")
                        .header(HttpHeaders.AUTHORIZATION, OPERATOR))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].transactionId").value("AMOUNT"));

        String allIdsPayload = "{\"ids\":" + json.writeValueAsString(ids) + ",\"note\":\"Batch verified\"}";
        mvc.perform(authorized(post("/api/discrepancies/bulk/submit")
                        .contentType(MediaType.APPLICATION_JSON).content(allIdsPayload), OPERATOR))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.processedCount").value(4));

        // Reviewer cannot bulk-review when one ID is invalid/already closed; transaction must remain atomic.
        String firstTwoPayload = "{\"ids\":[" + ids.get(0) + "," + ids.get(1) + "],\"note\":\"Approved\"}";
        mvc.perform(authorized(post("/api/discrepancies/bulk/review")
                        .contentType(MediaType.APPLICATION_JSON).content(firstTwoPayload), REVIEWER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.processedCount").value(2));

        String mixedPayload = "{\"ids\":[" + ids.get(2) + "," + ids.get(0) + "],\"note\":\"Should rollback\"}";
        mvc.perform(authorized(post("/api/discrepancies/bulk/review")
                        .contentType(MediaType.APPLICATION_JSON).content(mixedPayload), REVIEWER))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_TRANSITION"));
        // ids.get(2) must still be IN_REVIEW because the mixed bulk request rolled back atomically.
        mvc.perform(get("/api/discrepancies/{id}", ids.get(2)).header(HttpHeaders.AUTHORIZATION, REVIEWER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.discrepancy.status").value("IN_REVIEW"));

        String remainingPayload = "{\"ids\":[" + ids.get(2) + "," + ids.get(3) + "],\"note\":\"Approved\"}";
        mvc.perform(authorized(post("/api/discrepancies/bulk/review")
                        .contentType(MediaType.APPLICATION_JSON).content(remainingPayload), REVIEWER))
                .andExpect(status().isOk());
        mvc.perform(get("/api/batches/{date}/discrepancies/summary", date)
                        .header(HttpHeaders.AUTHORIZATION, OPERATOR))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resolved").value(true))
                .andExpect(jsonPath("$.closedCount").value(4));

        mvc.perform(get("/api/batches").param("status", "SUCCEEDED").param("before", date.plusDays(1).toString())
                        .param("limit", "5").header(HttpHeaders.AUTHORIZATION, OPERATOR)
                        .header("X-Request-ID", "it-req-001"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-ID", "it-req-001"))
                .andExpect(jsonPath("$.items[0].businessDate").value(date.toString()));
    }

    private void importBoth(LocalDate date) throws Exception {
        mvc.perform(upload(date, "INTERNAL", INTERNAL)).andExpect(status().isCreated());
        mvc.perform(upload(date, "CHANNEL", CHANNEL)).andExpect(status().isCreated());
    }

    private MockHttpServletRequestBuilder inbox(LocalDate afterDate, long afterId, String auth) {
        return get("/api/discrepancies/inbox").param("afterDate", afterDate.toString())
                .param("afterId", Long.toString(afterId)).header(HttpHeaders.AUTHORIZATION, auth);
    }

    private MockHttpServletRequestBuilder upload(LocalDate date, String source, String csv) throws Exception {
        return authorized(multipart("/api/batches/{date}/imports/{source}", date, source)
                .file(new MockMultipartFile("file", "statement.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8))),
                OPERATOR);
    }

    private MockHttpServletRequestBuilder action(String action, long id, String auth)
            throws Exception {
        return authorized(post("/api/discrepancies/{id}/{action}", id, action)
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"note":"Checked against source statement"}
                        """), auth);
    }

    private MockHttpServletRequestBuilder authorized(MockHttpServletRequestBuilder request, String auth)
            throws Exception {
        var response = mvc.perform(get("/api/csrf").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk()).andReturn().getResponse();
        Cookie cookie = response.getCookie("XSRF-TOKEN");
        var token = json.readTree(response.getContentAsString());
        return request.header(HttpHeaders.AUTHORIZATION, auth).cookie(cookie)
                .header(token.get("headerName").asText(), token.get("token").asText());
    }

    private List<Integer> parallelRequests(MockHttpServletRequestBuilder first, MockHttpServletRequestBuilder second)
            throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var firstResult = executor.submit(() -> {
                start.await();
                return mvc.perform(first).andReturn().getResponse().getStatus();
            });
            var secondResult = executor.submit(() -> {
                start.await();
                return mvc.perform(second).andReturn().getResponse().getStatus();
            });
            start.countDown();
            return List.of(firstResult.get(10, TimeUnit.SECONDS), secondResult.get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }

    private int count(String table, LocalDate date) {
        return database.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE business_date = ?", Integer.class, date);
    }

    private long amountDiscrepancyId(LocalDate date) {
        return database.queryForObject(
                "SELECT id FROM discrepancy WHERE business_date = ? AND transaction_id = 'AMOUNT'", Long.class, date);
    }

    private static LocalDate newTestDate() {
        return LocalDate.of(8000, 1, 1).plusDays(ThreadLocalRandom.current().nextInt(700_000));
    }

    private static String basic(String credentials) {
        return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }
}
