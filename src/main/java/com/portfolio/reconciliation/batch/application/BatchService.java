package com.portfolio.reconciliation.batch.application;

import com.portfolio.reconciliation.batch.domain.Batch;
import com.portfolio.reconciliation.batch.domain.Statement;
import com.portfolio.reconciliation.batch.domain.StatementConflictException;
import com.portfolio.reconciliation.batch.domain.StatementImport;
import com.portfolio.reconciliation.batch.domain.StatementSource;
import com.portfolio.reconciliation.shared.domain.BusinessDates;
import com.portfolio.reconciliation.shared.domain.BusinessException;
import com.portfolio.reconciliation.shared.domain.BusinessException.Type;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class BatchService {

    private static final Logger LOGGER = LoggerFactory.getLogger(BatchService.class);
    private static final int INSERT_CHUNK_SIZE = 500;
    private final BatchRepository repository;
    private final StatementReader statementReader;
    private final TransactionTemplate transaction;
    private final TransactionTemplate savepoint;
    private final MeterRegistry meterRegistry;

    BatchService(
            BatchRepository repository,
            StatementReader statementReader,
            PlatformTransactionManager manager,
            ObjectProvider<MeterRegistry> meterRegistry) {
        this.repository = repository;
        this.statementReader = statementReader;
        this.meterRegistry = meterRegistry.getIfAvailable();
        transaction = new TransactionTemplate(manager);
        savepoint = new TransactionTemplate(manager);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    public ImportResult importStatement(LocalDate date, StatementSource source, InputStream input, String actor) {
        BusinessDates.requireValid(date);
        var statement = statementReader.read(input);
        ImportResult result = transaction.execute(ignored -> {
            repository.ensureBatch(date);
            Batch batch = repository.lockBatch(date);
            List<StatementImport> imports = repository.findImports(date);
            for (StatementImport existing : imports) {
                if (existing.source() == source) {
                    if (existing.contentSha256().equals(statement.fingerprint())) {
                        return new ImportResult(existing, true);
                    }
                    countImport(source, "conflict");
                    var original = repository.findEntries(date, source);
                    throw new StatementConflictException(statement.compareWith(original));
                }
            }
            if (batch.attemptCount() > 0) {
                countImport(source, "sealed");
                throw conflict("BATCH_SEALED", "Statements are frozen once reconciliation has started");
            }
            List<Statement.Entry> entries = statement.entries();
            repository.insertImport(date, source, statement.fingerprint(), entries.size(), actor);
            for (int start = 0; start < entries.size(); start += INSERT_CHUNK_SIZE) {
                repository.insertEntries(date, source, entries.subList(start, Math.min(start + INSERT_CHUNK_SIZE, entries.size())));
            }
            StatementImport imported = repository.findImports(date).stream()
                    .filter(item -> item.source() == source).findFirst().orElseThrow();
            return new ImportResult(imported, false);
        });
        countImport(source, result.duplicate() ? "duplicate" : "created");
        LOGGER.info("Statement import completed: date={} source={} actor={} rows={} duplicate={}",
                date, source, actor, result.statement().rowCount(), result.duplicate());
        return result;
    }

    @Transactional
    public Batch run(LocalDate date) {
        BusinessDates.requireValid(date);
        Batch batch = requireBatch(repository.lockBatch(date));
        if (batch.status() == Batch.Status.SUCCEEDED) {
            return batch;
        }
        if (repository.findImports(date).size() != StatementSource.values().length) {
            throw conflict("STATEMENTS_INCOMPLETE", "Import both statements before starting reconciliation");
        }
        try {
            // Keep the batch lock while rolling back partial output to the savepoint on failure.
            savepoint.executeWithoutResult(ignored -> {
                int differenceCount = repository.insertDiscrepancies(date);
                repository.markSucceeded(date, differenceCount);
            });
            countRun("succeeded");
        } catch (DataAccessException exception) {
            LOGGER.warn("Reconciliation write failed for business date {}", date, exception);
            repository.markFailed(date);
            countRun("failed");
        }
        Batch updated = repository.findBatch(date);
        LOGGER.info("Reconciliation run finished: date={} status={} attempts={} differences={}",
                date, updated.status(), updated.attemptCount(), updated.differenceCount());
        return updated;
    }

    @Transactional(readOnly = true)
    public BatchDetails get(LocalDate date) {
        BusinessDates.requireValid(date);
        return new BatchDetails(requireBatch(repository.findBatch(date)), repository.findImports(date));
    }

    @Transactional(readOnly = true)
    public BatchHistory history(LocalDate before, Batch.Status status, int limit) {
        BusinessDates.requireValid(before);
        var items = repository.history(before, status, limit + 1);
        if (items.size() <= limit) {
            return new BatchHistory(items, null);
        }
        return new BatchHistory(List.copyOf(items.subList(0, limit)), items.get(limit - 1).businessDate());
    }

    private void countImport(StatementSource source, String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter("reconciliation.imports", "source", source.name(), "outcome", outcome).increment();
        }
    }

    private void countRun(String status) {
        if (meterRegistry != null) {
            meterRegistry.counter("reconciliation.runs", "status", status).increment();
        }
    }

    private static Batch requireBatch(Batch batch) {
        if (batch == null) {
            throw new BusinessException(Type.NOT_FOUND, "BATCH_NOT_FOUND", "No batch exists for this date");
        }
        return batch;
    }

    private static BusinessException conflict(String code, String message) {
        return new BusinessException(Type.CONFLICT, code, message);
    }

    public record ImportResult(StatementImport statement, boolean duplicate) {}

    public record BatchDetails(Batch batch, List<StatementImport> imports) {}

    public record BatchHistory(List<Batch> items, LocalDate nextBefore) {}
}
