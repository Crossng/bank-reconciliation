package com.portfolio.reconciliation.discrepancy.application;

import static com.portfolio.reconciliation.discrepancy.domain.Discrepancy.Status.CLOSED;
import static com.portfolio.reconciliation.discrepancy.domain.Discrepancy.Status.IN_REVIEW;
import static com.portfolio.reconciliation.discrepancy.domain.Discrepancy.Status.OPEN;

import com.portfolio.reconciliation.discrepancy.domain.CurrencyExposure;
import com.portfolio.reconciliation.discrepancy.domain.Discrepancy;
import com.portfolio.reconciliation.discrepancy.domain.DiscrepancyAudit;
import com.portfolio.reconciliation.discrepancy.domain.DiscrepancySummary;
import com.portfolio.reconciliation.shared.domain.BusinessDates;
import com.portfolio.reconciliation.shared.domain.BusinessException;
import com.portfolio.reconciliation.shared.domain.BusinessException.Type;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDate;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DiscrepancyService {

    private static final Logger LOGGER = LoggerFactory.getLogger(DiscrepancyService.class);
    private static final int MAX_BATCH_DISCREPANCIES = 40_000;
    public static final int MAX_BULK_SIZE = 100;

    private final DiscrepancyRepository repository;
    private final MeterRegistry meterRegistry;

    DiscrepancyService(DiscrepancyRepository repository, ObjectProvider<MeterRegistry> meterRegistry) {
        this.repository = repository;
        this.meterRegistry = meterRegistry.getIfAvailable();
    }

    public Page page(LocalDate date, DiscrepancyFilter filter, long afterId, int limit) {
        BusinessDates.requireValid(date);
        var results = repository.page(date, filter, afterId, limit + 1);
        if (results.size() <= limit) {
            return new Page(results, null);
        }
        return new Page(List.copyOf(results.subList(0, limit)), results.get(limit - 1).id());
    }

    public List<Discrepancy> export(LocalDate date, DiscrepancyFilter filter) {
        BusinessDates.requireValid(date);
        return repository.page(date, filter, 0, MAX_BATCH_DISCREPANCIES);
    }

    @Transactional(readOnly = true)
    public BatchSummary summary(LocalDate date) {
        BusinessDates.requireValid(date);
        DiscrepancySummary counts = repository.summary(date);
        List<CurrencyExposure> currencies = repository.currencyExposures(date);
        return new BatchSummary(counts, currencies);
    }

    public InboxPage inbox(
            Discrepancy.Status status, InboxFilter filter, LocalDate afterDate, Long afterId, int limit) {
        if (filter != null) {
            BusinessDates.requireValid(filter.businessDate());
        }
        if ((afterDate == null) != (afterId == null)
                || (afterDate != null && (afterDate.getYear() < 1000 || afterDate.getYear() > 9999))) {
            throw new BusinessException(Type.INVALID_INPUT, "INVALID_INBOX_CURSOR",
                    "Pass a valid business date and a discrepancy ID together");
        }
        var results = repository.inbox(status, filter, afterDate, afterId, limit + 1);
        if (results.size() <= limit) {
            return new InboxPage(results, null);
        }
        Discrepancy last = results.get(limit - 1);
        return new InboxPage(List.copyOf(results.subList(0, limit)), new InboxCursor(last.businessDate(), last.id()));
    }

    @Transactional(readOnly = true)
    public long inboxCount(Discrepancy.Status status) {
        return repository.countByStatus(status);
    }

    @Transactional(readOnly = true)
    public Details get(long id) {
        return new Details(requireDiscrepancy(repository.find(id)), repository.audit(id));
    }

    @Transactional
    public Details submit(long id, String actor, String note) {
        submitLocked(id, actor, note);
        countTransition("submit", 1);
        return get(id);
    }

    @Transactional
    public Details review(long id, String actor, String note) {
        reviewLocked(id, actor, note);
        countTransition("review", 1);
        return get(id);
    }

    @Transactional
    public Details returnToOperator(long id, String actor, String note) {
        returnLocked(id, actor, note);
        countTransition("return", 1);
        return get(id);
    }

    @Transactional
    public BulkResult bulkSubmit(List<Long> ids, String actor, String note) {
        List<Long> sortedIds = normalizeBulkIds(ids);
        for (long id : sortedIds) {
            submitLocked(id, actor, note);
        }
        countTransition("submit", sortedIds.size());
        LOGGER.info("Bulk submit completed: actor={} count={}", actor, sortedIds.size());
        return new BulkResult(sortedIds.size(), sortedIds);
    }

    @Transactional
    public BulkResult bulkReview(List<Long> ids, String actor, String note) {
        List<Long> sortedIds = normalizeBulkIds(ids);
        for (long id : sortedIds) {
            reviewLocked(id, actor, note);
        }
        countTransition("review", sortedIds.size());
        LOGGER.info("Bulk review completed: actor={} count={}", actor, sortedIds.size());
        return new BulkResult(sortedIds.size(), sortedIds);
    }

    @Transactional
    public BulkResult bulkReturn(List<Long> ids, String actor, String note) {
        List<Long> sortedIds = normalizeBulkIds(ids);
        for (long id : sortedIds) {
            returnLocked(id, actor, note);
        }
        countTransition("return", sortedIds.size());
        LOGGER.info("Bulk return completed: actor={} count={}", actor, sortedIds.size());
        return new BulkResult(sortedIds.size(), sortedIds);
    }

    private void submitLocked(long id, String actor, String note) {
        var current = requireDiscrepancy(repository.lock(id));
        current.verifySubmission();
        repository.submit(id, actor);
        repository.appendAudit(id, OPEN, IN_REVIEW, actor, note);
    }

    private void reviewLocked(long id, String actor, String note) {
        var current = requireDiscrepancy(repository.lock(id));
        current.verifyReview(actor);
        repository.close(id);
        repository.appendAudit(id, IN_REVIEW, CLOSED, actor, note);
    }

    private void returnLocked(long id, String actor, String note) {
        var current = requireDiscrepancy(repository.lock(id));
        current.verifyReview(actor);
        repository.returnToOperator(id);
        repository.appendAudit(id, IN_REVIEW, OPEN, actor, note);
    }

    private static List<Long> normalizeBulkIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new BusinessException(Type.INVALID_INPUT, "INVALID_BULK_IDS", "Select at least one discrepancy");
        }
        List<Long> sorted = ids.stream()
                .filter(id -> id != null && id > 0)
                .distinct()
                .sorted()
                .toList();
        if (sorted.isEmpty() || sorted.size() != ids.stream().distinct().count() || sorted.size() > MAX_BULK_SIZE) {
            throw new BusinessException(Type.INVALID_INPUT, "INVALID_BULK_IDS",
                    "Provide between 1 and " + MAX_BULK_SIZE + " positive discrepancy IDs");
        }
        return sorted;
    }

    private void countTransition(String action, int count) {
        if (meterRegistry != null) {
            meterRegistry.counter("reconciliation.discrepancies.transitions", "action", action).increment(count);
        }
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

    public record BatchSummary(DiscrepancySummary counts, List<CurrencyExposure> currencies) {}

    public record BulkResult(int processedCount, List<Long> processedIds) {}
}
