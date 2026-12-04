package com.neobank.transfer.service;

import com.neobank.common.exception.ApiException;
import com.neobank.common.outbox.OutboxService;
import com.neobank.common.transaction.FinancialTransactionRetry;
import com.neobank.ledger.entity.LedgerEntry;
import com.neobank.ledger.service.LedgerService;
import com.neobank.transfer.entity.Transaction;
import com.neobank.transfer.repository.TransactionRepository;
import com.neobank.wallet.service.WalletService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

@Service
public class TransferService {

    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;

    private final TransactionRepository transactionRepository;
    private final TransferPersistence transferPersistence;
    private final WalletService walletService;
    private final LedgerService ledgerService;
    private final OutboxService outboxService;
    private final FinancialTransactionRetry financialTransactionRetry;

    public TransferService(TransactionRepository transactionRepository,
            TransferPersistence transferPersistence,
            WalletService walletService,
            LedgerService ledgerService,
            OutboxService outboxService,
            FinancialTransactionRetry financialTransactionRetry) {
        this.transactionRepository = transactionRepository;
        this.transferPersistence = transferPersistence;
        this.walletService = walletService;
        this.ledgerService = ledgerService;
        this.outboxService = outboxService;
        this.financialTransactionRetry = financialTransactionRetry;
    }

    public Transaction transfer(Long senderId,
            Long receiverId,
            BigDecimal amount,
            String idempotencyKey) {
        validateRequest(senderId, receiverId, amount, idempotencyKey);
        if (senderId.equals(receiverId)) {
            throw ApiException.badRequest("SELF_TRANSFER", "Cannot transfer to yourself");
        }

        String requestHash = requestHash(senderId, receiverId, amount);
        return financialTransactionRetry.execute(
                "p2p-transfer",
                () -> transferWithinTransaction(senderId, receiverId, amount, idempotencyKey, requestHash));
    }

    private Transaction transferWithinTransaction(
            Long senderId,
            Long receiverId,
            BigDecimal amount,
            String idempotencyKey,
            String requestHash) {
        TransferPersistence.Reservation reservation = transferPersistence.reserve(
                senderId, receiverId, amount, idempotencyKey, requestHash);
        if (!reservation.created()) {
            return replayOrConflict(reservation, senderId, receiverId, amount, requestHash);
        }

        Transaction tx = transactionRepository.findById(reservation.transactionId())
                .orElseThrow(() -> new IllegalStateException("Reserved transfer was not persisted"));
        tx.markProcessing();

        walletService.transferWallets(
                senderId, receiverId, amount, senderId + ":" + tx.getId());
        Long senderWalletId = walletService.getByUserId(senderId).getId();
        Long receiverWalletId = walletService.getByUserId(receiverId).getId();

        String ref = UUID.randomUUID().toString();
        ledgerService.record(
                LedgerEntry.debit(senderWalletId, amount, "P2P", ref, "Sent to #" + receiverId));
        ledgerService.record(
                LedgerEntry.credit(receiverWalletId, amount, "P2P", ref, "Received from #" + senderId));

        tx.markSuccess();
        outboxService.save("TRANSFER_COMPLETED", Map.of(
                "transferId", tx.getId(),
                "senderId", senderId,
                "receiverId", receiverId,
                "amount", amount.toPlainString()));

        return tx;
    }

    private Transaction replayOrConflict(
            TransferPersistence.Reservation reservation,
            Long senderId,
            Long receiverId,
            BigDecimal amount,
            String requestHash) {
        String storedHash = reservation.requestHash();
        if (storedHash == null) {
            storedHash = requestHash(
                    reservation.senderId(),
                    reservation.receiverId(),
                    reservation.amount());
        }
        if (!MessageDigest.isEqual(
                storedHash.getBytes(StandardCharsets.US_ASCII),
                requestHash.getBytes(StandardCharsets.US_ASCII))) {
            throw ApiException.conflict(
                    "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different transfer request");
        }
        if (!reservation.senderId().equals(senderId)
                || !reservation.receiverId().equals(receiverId)
                || reservation.amount().compareTo(amount) != 0) {
            throw ApiException.conflict(
                    "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different transfer request");
        }
        if (!"SUCCESS".equals(reservation.status())) {
            throw ApiException.conflict(
                    "TRANSFER_OUTCOME_UNRESOLVED",
                    "Transfer outcome is unresolved; do not retry with a new idempotency key");
        }
        return transactionRepository.findById(reservation.transactionId())
                .orElseThrow(() -> new IllegalStateException("Existing transfer was not found"));
    }

    private static void validateRequest(
            Long senderId,
            Long receiverId,
            BigDecimal amount,
            String idempotencyKey) {
        if (senderId == null || receiverId == null) {
            throw ApiException.badRequest("INVALID_TRANSFER", "Sender and receiver are required");
        }
        if (amount == null || amount.signum() <= 0 || amount.scale() > 2) {
            throw ApiException.badRequest(
                    "INVALID_AMOUNT", "Amount must be positive with at most two decimal places");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()
                || idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw ApiException.badRequest(
                    "INVALID_IDEMPOTENCY_KEY", "Idempotency key must be 1 to 128 characters");
        }
    }

    private static String requestHash(Long senderId, Long receiverId, BigDecimal amount) {
        String canonicalAmount = amount.stripTrailingZeros().toPlainString();
        String canonicalRequest = senderId + "\n" + receiverId + "\n" + canonicalAmount + "\nINR";
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonicalRequest.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }
}
