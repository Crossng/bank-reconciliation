package com.portfolio.reconciliation.discrepancy.application;

import com.portfolio.reconciliation.discrepancy.domain.Discrepancy;
import com.portfolio.reconciliation.discrepancy.domain.DiscrepancyAudit;
import java.time.LocalDate;
import java.util.List;

public interface DiscrepancyRepository {

    Discrepancy find(long id);

    Discrepancy lock(long id);

    List<Discrepancy> page(LocalDate date, DiscrepancyFilter filter, long afterId, int limit);

    List<Discrepancy> inbox(Discrepancy.Status status, LocalDate afterDate, Long afterId, int limit);

    void submit(long id, String actor);

    void close(long id);

    void returnToOperator(long id);

    void appendAudit(long id, Discrepancy.Status from, Discrepancy.Status to, String actor, String note);

    List<DiscrepancyAudit> audit(long id);
}
