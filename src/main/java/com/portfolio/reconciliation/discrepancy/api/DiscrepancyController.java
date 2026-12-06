package com.portfolio.reconciliation.discrepancy.api;

import com.portfolio.reconciliation.discrepancy.application.DiscrepancyFilter;
import com.portfolio.reconciliation.discrepancy.application.DiscrepancyService;
import com.portfolio.reconciliation.discrepancy.domain.Discrepancy;
import com.portfolio.reconciliation.discrepancy.domain.DiscrepancyAudit;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.LocalDate;
import java.util.List;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class DiscrepancyController {

    private static final String TRANSACTION_ID = "[A-Za-z0-9_-]{1,64}";
    private final DiscrepancyService service;

    DiscrepancyController(DiscrepancyService service) {
        this.service = service;
    }

    @GetMapping("/api/discrepancies/inbox")
    InboxResponse inbox(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate afterDate,
            @RequestParam(required = false) @Min(1) Long afterId,
            @RequestParam(defaultValue = "25") @Min(1) @Max(100) int limit,
            HttpServletRequest request) {
        var status = request.isUserInRole("REVIEWER") ? Discrepancy.Status.IN_REVIEW : Discrepancy.Status.OPEN;
        var result = service.inbox(status, afterDate, afterId, limit);
        return new InboxResponse(result.items().stream().map(CaseResponse::from).toList(), result.nextCursor());
    }

    @GetMapping("/api/batches/{date}/discrepancies")
    PageResponse page(
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(defaultValue = "0") @Min(0) long afterId,
            @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit,
            @RequestParam(required = false) Discrepancy.Status status,
            @RequestParam(required = false) Discrepancy.Kind kind,
            @RequestParam(required = false) @Pattern(regexp = TRANSACTION_ID) String transactionId) {
        var result = service.page(date, new DiscrepancyFilter(status, kind, transactionId), afterId, limit);
        return new PageResponse(result.items().stream().map(CaseResponse::from).toList(), result.nextAfterId());
    }

    @GetMapping(value = "/api/batches/{date}/discrepancies/export", produces = "text/csv")
    ResponseEntity<byte[]> export(
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) Discrepancy.Status status,
            @RequestParam(required = false) Discrepancy.Kind kind,
            @RequestParam(required = false) @Pattern(regexp = TRANSACTION_ID) String transactionId) throws IOException {
        var items = service.export(date, new DiscrepancyFilter(status, kind, transactionId));
        var csv = new StringBuilder();
        try (var printer = new CSVPrinter(csv, CSVFormat.DEFAULT)) {
            printer.printRecord("transaction_id", "kind", "internal_amount", "internal_currency",
                    "channel_amount", "channel_currency", "status");
            for (Discrepancy item : items) {
                String id = item.transactionId();
                // A hyphen is the only formula prefix permitted in an imported transaction ID.
                printer.printRecord(id.startsWith("-") ? "'" + id : id, item.kind(),
                        amountText(item.internalAmount()), item.internalCurrency(),
                        amountText(item.channelAmount()), item.channelCurrency(), item.status());
            }
        }
        String attachment = ContentDisposition.attachment().filename("discrepancies-" + date + ".csv").build().toString();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, attachment)
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv.toString().getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/api/discrepancies/{id}")
    DetailsResponse get(@PathVariable long id) {
        return DetailsResponse.from(service.get(id));
    }

    @PostMapping("/api/discrepancies/{id}/submit")
    DetailsResponse submit(
            @PathVariable long id, @Valid @RequestBody Note request, Principal principal) {
        return DetailsResponse.from(service.submit(id, principal.getName(), request.note().strip()));
    }

    @PostMapping("/api/discrepancies/{id}/review")
    DetailsResponse review(
            @PathVariable long id, @Valid @RequestBody Note request, Principal principal) {
        return DetailsResponse.from(service.review(id, principal.getName(), request.note().strip()));
    }

    @PostMapping("/api/discrepancies/{id}/return")
    DetailsResponse returnToOperator(
            @PathVariable long id, @Valid @RequestBody Note request, Principal principal) {
        return DetailsResponse.from(service.returnToOperator(id, principal.getName(), request.note().strip()));
    }

    private static String amountText(BigDecimal amount) {
        return amount == null ? null : amount.toPlainString();
    }

    record Note(@NotBlank @Size(max = 500) String note) {}

    record PageResponse(List<CaseResponse> items, Long nextAfterId) {}

    record InboxResponse(List<CaseResponse> items, DiscrepancyService.InboxCursor nextCursor) {}

    record DetailsResponse(CaseResponse discrepancy, List<DiscrepancyAudit> audit) {
        static DetailsResponse from(DiscrepancyService.Details details) {
            return new DetailsResponse(CaseResponse.from(details.discrepancy()), details.audit());
        }
    }

    record CaseResponse(
            long id, LocalDate businessDate, String transactionId, Discrepancy.Kind kind,
            BigDecimal internalAmount, String internalCurrency, BigDecimal channelAmount, String channelCurrency,
            Discrepancy.Status status, String submittedBy, String internalAmountText, String channelAmountText
    ) {
        static CaseResponse from(Discrepancy item) {
            return new CaseResponse(item.id(), item.businessDate(), item.transactionId(), item.kind(),
                    item.internalAmount(), item.internalCurrency(), item.channelAmount(), item.channelCurrency(),
                    item.status(), item.submittedBy(), amountText(item.internalAmount()), amountText(item.channelAmount()));
        }
    }
}
