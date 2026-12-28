package com.portfolio.reconciliation.batch.application;

import com.portfolio.reconciliation.batch.domain.Batch;
import com.portfolio.reconciliation.batch.domain.Statement;
import com.portfolio.reconciliation.batch.domain.StatementImport;
import com.portfolio.reconciliation.batch.domain.StatementSource;
import java.time.LocalDate;
import java.util.List;

public interface BatchRepository {

    void ensureBatch(LocalDate date);

    Batch findBatch(LocalDate date);

    Batch lockBatch(LocalDate date);

    List<Batch> history(LocalDate before, Batch.Status status, int limit);

    List<StatementImport> findImports(LocalDate date);

    List<Statement.Entry> findEntries(LocalDate date, StatementSource source);

    void insertImport(LocalDate date, StatementSource source, String fingerprint, int size, String actor);

    void insertEntries(LocalDate date, StatementSource source, List<Statement.Entry> entries);

    int insertDiscrepancies(LocalDate date);

    void markSucceeded(LocalDate date, int differenceCount);

    void markFailed(LocalDate date);
}
