package com.portfolio.reconciliation.batch.infrastructure.persistence;

import com.portfolio.reconciliation.batch.application.BatchRepository;
import org.apache.ibatis.annotations.Mapper;

@Mapper
interface BatchMapper extends BatchRepository {
}
