package com.portfolio.reconciliation.batch.application;

import com.portfolio.reconciliation.batch.domain.Batch;
import com.portfolio.reconciliation.batch.domain.Statement;
import com.portfolio.reconciliation.batch.domain.StatementImport;
import com.portfolio.reconciliation.batch.domain.StatementSource;
import com.portfolio.reconciliation.shared.domain.BusinessException;
import com.portfolio.reconciliation.shared.domain.BusinessException.Type;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    BatchService(BatchRepository repository, StatementReader statementReader, PlatformTransactionManager manager) {
        this.repository = repository;
        this.statementReader = statementReader;
        transaction = new TransactionTemplate(manager);
        savepoint = new TransactionTemplate(manager);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    public ImportResult importStatement(LocalDate date, StatementSource source, InputStream input, String actor) {
        var statement = statementReader.read(input);
        return transaction.execute(ignored -> {
            repository.ensureBatch(date);
            Batch batch = repository.lockBatch(date);
            List<StatementImport> imports = repository.findImports(date);
            for (StatementImport existing : imports) {
                if (existing.source() == source) {
                    if (existing.contentSha256().equals(statement.fingerprint())) {
                        return new ImportResult(existing, true);
                    }
                    throw conflict("STATEMENT_CONFLICT", "A different statement already exists for this date and source");
                }
            }
            if (batch.attemptCount() > 0) {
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
    }

    @Transactional
    public Batch run(LocalDate date) {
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
        } catch (DataAccessException exception) {
            LOGGER.warn("Reconciliation write failed for business date {}", date, exception);
            repository.markFailed(date);
        }
        return repository.findBatch(date);
    }

    @Transactional(readOnly = true)
    public BatchDetails get(LocalDate date) {
        return new BatchDetails(requireBatch(repository.findBatch(date)), repository.findImports(date));
    }

    @Transactional(readOnly = true)
    public BatchHistory history(LocalDate before, int limit) {
        var items = repository.history(before, limit + 1);
        if (items.size() <= limit) {
            return new BatchHistory(items, null);
        }
        return new BatchHistory(List.copyOf(items.subList(0, limit)), items.get(limit - 1).businessDate());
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
