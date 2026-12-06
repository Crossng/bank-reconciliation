package com.portfolio.reconciliation.batch.application;

import com.portfolio.reconciliation.batch.domain.Statement;
import java.io.InputStream;

public interface StatementReader {

    Statement read(InputStream input);
}
