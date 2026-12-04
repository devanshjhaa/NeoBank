package com.neobank.common.transaction;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FinancialTransactionRetryTest {

    private final RecordingTransactionManager transactionManager = new RecordingTransactionManager();
    private final FinancialTransactionRetry retry = new FinancialTransactionRetry(transactionManager);

    @AfterEach
    void clearTransactionState() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void retriesDeadlocksAndSerializationFailuresInFreshTransactions() {
        AtomicInteger workAttempts = new AtomicInteger();

        String result = retry.execute("test-operation", () -> {
            int attempt = workAttempts.incrementAndGet();
            if (attempt == 1) {
                throw sqlFailure("40P01");
            }
            if (attempt == 2) {
                throw sqlFailure("40001");
            }
            return "committed";
        });

        assertThat(result).isEqualTo("committed");
        assertThat(workAttempts).hasValue(3);
        assertThat(transactionManager.begins).isEqualTo(3);
        assertThat(transactionManager.rollbacks).isEqualTo(2);
        assertThat(transactionManager.commits).isEqualTo(1);
    }

    @Test
    void doesNotRetryOtherDatabaseOrBusinessFailures() {
        RuntimeException failure = sqlFailure("23505");
        AtomicInteger workAttempts = new AtomicInteger();

        assertThatThrownBy(() -> retry.execute("test-operation", () -> {
            workAttempts.incrementAndGet();
            throw failure;
        })).isSameAs(failure);

        assertThat(workAttempts).hasValue(1);
        assertThat(transactionManager.begins).isEqualTo(1);
        assertThat(transactionManager.rollbacks).isEqualTo(1);
        assertThat(transactionManager.commits).isZero();
    }

    @Test
    void stopsAfterThreeFailedAttempts() {
        RuntimeException failure = sqlFailure("40P01");
        AtomicInteger workAttempts = new AtomicInteger();

        assertThatThrownBy(() -> retry.execute("test-operation", () -> {
            workAttempts.incrementAndGet();
            throw failure;
        })).isSameAs(failure);

        assertThat(workAttempts).hasValue(3);
        assertThat(transactionManager.begins).isEqualTo(3);
        assertThat(transactionManager.rollbacks).isEqualTo(3);
        assertThat(transactionManager.commits).isZero();
    }

    @Test
    void refusesToRetryInsideAnExistingTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        AtomicInteger workAttempts = new AtomicInteger();

        assertThatThrownBy(() -> retry.execute("test-operation", () -> {
            workAttempts.incrementAndGet();
            return "unreachable";
        })).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must own the transaction boundary");

        assertThat(workAttempts).hasValue(0);
        assertThat(transactionManager.begins).isZero();
    }

    private static RuntimeException sqlFailure(String sqlState) {
        return new RuntimeException("Simulated database failure", new SQLException("database error", sqlState));
    }

    private static final class RecordingTransactionManager implements PlatformTransactionManager {

        private int begins;
        private int commits;
        private int rollbacks;

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            begins++;
            return new SimpleTransactionStatus();
        }

        @Override
        public void commit(TransactionStatus status) {
            commits++;
        }

        @Override
        public void rollback(TransactionStatus status) {
            rollbacks++;
        }
    }
}
