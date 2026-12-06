package com.portfolio.reconciliation.discrepancy.application;

import static com.portfolio.reconciliation.discrepancy.domain.Discrepancy.Status.CLOSED;
import static com.portfolio.reconciliation.discrepancy.domain.Discrepancy.Status.IN_REVIEW;
import static com.portfolio.reconciliation.discrepancy.domain.Discrepancy.Status.OPEN;

import com.portfolio.reconciliation.discrepancy.domain.Discrepancy;
import com.portfolio.reconciliation.discrepancy.domain.DiscrepancyAudit;
import com.portfolio.reconciliation.shared.domain.BusinessException;
import com.portfolio.reconciliation.shared.domain.BusinessException.Type;
import java.time.LocalDate;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DiscrepancyService {

    private static final int MAX_BATCH_DISCREPANCIES = 40_000;
    private final DiscrepancyRepository repository;

    DiscrepancyService(DiscrepancyRepository repository) {
        this.repository = repository;
    }

    public Page page(LocalDate date, DiscrepancyFilter filter, long afterId, int limit) {
        var results = repository.page(date, filter, afterId, limit + 1);
        if (results.size() <= limit) {
            return new Page(results, null);
        }
        return new Page(List.copyOf(results.subList(0, limit)), results.get(limit - 1).id());
    }

    public List<Discrepancy> export(LocalDate date, DiscrepancyFilter filter) {
        return repository.page(date, filter, 0, MAX_BATCH_DISCREPANCIES);
    }

    public InboxPage inbox(Discrepancy.Status status, LocalDate afterDate, Long afterId, int limit) {
        if ((afterDate == null) != (afterId == null)
                || (afterDate != null && (afterDate.getYear() < 1000 || afterDate.getYear() > 9999))) {
            throw new BusinessException(Type.INVALID_INPUT, "INVALID_INBOX_CURSOR",
                    "Pass a valid business date and a discrepancy ID together");
        }
        var results = repository.inbox(status, afterDate, afterId, limit + 1);
        if (results.size() <= limit) {
            return new InboxPage(results, null);
        }
        Discrepancy last = results.get(limit - 1);
        return new InboxPage(List.copyOf(results.subList(0, limit)), new InboxCursor(last.businessDate(), last.id()));
    }

    @Transactional(readOnly = true)
    public Details get(long id) {
        return new Details(requireDiscrepancy(repository.find(id)), repository.audit(id));
    }

    @Transactional
    public Details submit(long id, String actor, String note) {
        var current = requireDiscrepancy(repository.lock(id));
        current.verifySubmission();
        repository.submit(id, actor);
        repository.appendAudit(id, OPEN, IN_REVIEW, actor, note);
        return get(id);
    }

    @Transactional
    public Details review(long id, String actor, String note) {
        var current = requireDiscrepancy(repository.lock(id));
        current.verifyReview(actor);
        repository.close(id);
        repository.appendAudit(id, IN_REVIEW, CLOSED, actor, note);
        return get(id);
    }

    @Transactional
    public Details returnToOperator(long id, String actor, String note) {
        var current = requireDiscrepancy(repository.lock(id));
        current.verifyReview(actor);
        repository.returnToOperator(id);
        repository.appendAudit(id, IN_REVIEW, OPEN, actor, note);
        return get(id);
    }

    private static Discrepancy requireDiscrepancy(Discrepancy discrepancy) {
        if (discrepancy == null) {
            throw new BusinessException(Type.NOT_FOUND, "DISCREPANCY_NOT_FOUND", "Discrepancy does not exist");
        }
        return discrepancy;
    }

    public record Details(Discrepancy discrepancy, List<DiscrepancyAudit> audit) {}

    public record Page(List<Discrepancy> items, Long nextAfterId) {}

    public record InboxPage(List<Discrepancy> items, InboxCursor nextCursor) {}

    public record InboxCursor(LocalDate businessDate, long id) {}
}
