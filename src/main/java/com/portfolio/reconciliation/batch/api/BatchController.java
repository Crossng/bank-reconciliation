package com.portfolio.reconciliation.batch.api;

import com.portfolio.reconciliation.batch.application.BatchService;
import com.portfolio.reconciliation.batch.domain.Batch;
import com.portfolio.reconciliation.batch.domain.StatementSource;
import com.portfolio.reconciliation.shared.domain.BusinessException;
import com.portfolio.reconciliation.shared.domain.BusinessException.Type;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.io.IOException;
import java.security.Principal;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return service.history(before, limit);
    }

    @PostMapping(path = "/{date}/imports/{source}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<BatchService.ImportResult> importStatement(
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @PathVariable StatementSource source, @RequestPart("file") MultipartFile file, Principal principal)
            throws IOException {
        if (date.getYear() < 1000 || date.getYear() > 9999) {
            throw new BusinessException(Type.INVALID_INPUT, "INVALID_DATE", "Year must be between 1000 and 9999");
        }
        try (var input = file.getInputStream()) {
            var result = service.importStatement(date, source, input, principal.getName());
            return ResponseEntity.status(result.duplicate() ? HttpStatus.OK : HttpStatus.CREATED).body(result);
        }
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
