package com.portfolio.reconciliation.batch.api;

import com.portfolio.reconciliation.batch.application.BatchService;
import com.portfolio.reconciliation.batch.domain.Batch;
import com.portfolio.reconciliation.batch.domain.StatementConflictException;
import com.portfolio.reconciliation.batch.domain.StatementSource;
import com.portfolio.reconciliation.shared.domain.BusinessDates;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.io.IOException;
import java.security.Principal;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/batches")
class BatchController {

    private final BatchService service;

    BatchController(BatchService service) {
        this.service = service;
    }

    @GetMapping
    BatchService.BatchHistory history(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate before,
            @RequestParam(required = false) Batch.Status status,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return service.history(before, status, limit);
    }

    @PostMapping(path = "/{date}/imports/{source}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<BatchService.ImportResult> importStatement(
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @PathVariable StatementSource source, @RequestPart("file") MultipartFile file, Principal principal)
            throws IOException {
        BusinessDates.requireValid(date);
        try (var input = file.getInputStream()) {
            var result = service.importStatement(date, source, input, principal.getName());
            return ResponseEntity.status(result.duplicate() ? HttpStatus.OK : HttpStatus.CREATED).body(result);
        }
    }

    @ExceptionHandler(StatementConflictException.class)
    ProblemDetail statementConflict(StatementConflictException exception) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, exception.getMessage());
        problem.setProperty("code", exception.code());
        problem.setProperty("differences", exception.differences());
        return problem;
    }

    @PostMapping("/{date}/run")
    Batch run(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return service.run(date);
    }

    @GetMapping("/{date}")
    BatchService.BatchDetails get(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return service.get(date);
    }
}
