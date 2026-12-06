package com.portfolio.reconciliation.discrepancy.infrastructure.persistence;

import com.portfolio.reconciliation.discrepancy.application.DiscrepancyRepository;
import org.apache.ibatis.annotations.Mapper;

@Mapper
interface DiscrepancyMapper extends DiscrepancyRepository {
}
