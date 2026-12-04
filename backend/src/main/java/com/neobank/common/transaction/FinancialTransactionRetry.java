package com.neobank.common.transaction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Component
public class FinancialTransactionRetry {

    private static final Logger log = LoggerFactory.getLogger(FinancialTransactionRetry.class);
    private static final Set<String> RETRYABLE_SQL_STATES = Set.of("40001", "40P01");
    private static final int MAX_ATTEMPTS = 3;
    private static final long INITIAL_BACKOFF_MILLIS = 20;
    private static final long MAX_BACKOFF_MILLIS = 100;

    private final TransactionTemplate transactionTemplate;

    public FinancialTransactionRetry(PlatformTransactionManager transactionManager) {
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public <T> T execute(String operation, Supplier<T> work) {
        if (operation == null || operation.isBlank()) {
            throw new IllegalArgumentException("Transaction operation is required");
        }
        Objects.requireNonNull(work, "Transaction work is required");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Financial retry must own the transaction boundary");
        }

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return transactionTemplate.execute(status -> work.get());
            } catch (RuntimeException ex) {
                String sqlState = retryableSqlState(ex);
                if (sqlState == null || attempt == MAX_ATTEMPTS) {
                    throw ex;
                }

                long delayMillis = backoffMillis(attempt);
                log.warn(
                        "Retrying financial transaction operation={} nextAttempt={} sqlState={} delayMs={}",
                        operation,
                        attempt + 1,
                        sqlState,
                        delayMillis);
                sleepBeforeRetry(delayMillis, ex);
            }
        }

        throw new IllegalStateException("Financial transaction retry attempts exhausted");
    }

    private static String retryableSqlState(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException
                    && RETRYABLE_SQL_STATES.contains(sqlException.getSQLState())) {
                return sqlException.getSQLState();
            }
        }
        return null;
    }

    private static long backoffMillis(int attempt) {
        long ceiling = Math.min(MAX_BACKOFF_MILLIS, INITIAL_BACKOFF_MILLIS << (attempt - 1));
        return ThreadLocalRandom.current().nextLong(ceiling + 1);
    }

    private static void sleepBeforeRetry(long delayMillis, RuntimeException failure) {
        try {
            TimeUnit.MILLISECONDS.sleep(delayMillis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            failure.addSuppressed(ex);
            throw failure;
        }
    }
}
