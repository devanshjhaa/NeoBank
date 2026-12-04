package com.neobank.wallet.service;

import com.neobank.common.exception.ApiException;
import com.neobank.ledger.service.JournalService;
import com.neobank.wallet.entity.Wallet;
import com.neobank.wallet.repository.WalletRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class WalletService {

    private final WalletRepository walletRepository;
    private final JournalService journalService;

    public WalletService(WalletRepository walletRepository, JournalService journalService) {
        this.walletRepository = walletRepository;
        this.journalService = journalService;
    }

    @Transactional
    public void createWalletIfAbsent(Long userId) {
        if (walletRepository.findByUserId(userId).isPresent()) {
            return;
        }
        Wallet wallet = walletRepository.save(Wallet.createForUser(userId));
        journalService.updateWalletProjection(wallet.getId(), wallet.getBalance());
    }

    @Transactional
    public Long creditWallet(Long userId, BigDecimal amount) {
        validateAmount(amount);
        Wallet wallet = walletRepository.findByUserIdForUpdate(userId)
                .orElseThrow(() -> ApiException.notFound("Wallet not found"));

        if (!wallet.isActive()) {
            throw ApiException.badRequest("WALLET_FROZEN", "Wallet is frozen");
        }

        wallet.credit(amount);
        journalService.recordWalletAdjustment(
                wallet.getId(), amount, true, UUID.randomUUID().toString());
        journalService.updateWalletProjection(wallet.getId(), wallet.getBalance());
        return wallet.getId();
    }

    @Transactional
    public void creditCapturedTopup(Long userId, BigDecimal amount, String providerPaymentId) {
        validateAmount(amount);
        Wallet wallet = walletRepository.findByUserIdForUpdate(userId)
                .orElseThrow(() -> ApiException.notFound("Wallet not found"));

        wallet.credit(amount);
        journalService.recordCapturedTopup(wallet.getId(), amount, providerPaymentId);
        journalService.updateWalletProjection(wallet.getId(), wallet.getBalance());
    }

    @Transactional
    public Long debitWallet(Long userId, BigDecimal amount) {
        validateAmount(amount);
        Wallet wallet = walletRepository.findByUserIdForUpdate(userId)
                .orElseThrow(() -> ApiException.notFound("Wallet not found"));

        if (!wallet.isActive()) {
            throw ApiException.badRequest("WALLET_FROZEN", "Wallet is frozen");
        }

        if (!wallet.hasSufficientBalance(amount)) {
            throw ApiException.badRequest("INSUFFICIENT_BALANCE",
                    "Balance " + wallet.getBalance() + " is less than " + amount);
        }

        wallet.debit(amount);
        journalService.recordWalletAdjustment(
                wallet.getId(), amount, false, UUID.randomUUID().toString());
        journalService.updateWalletProjection(wallet.getId(), wallet.getBalance());
        return wallet.getId();
    }

    @Transactional
    public void transferWallets(Long senderId, Long receiverId, BigDecimal amount, String sourceId) {
        validateAmount(amount);
        if (sourceId == null || sourceId.isBlank()) {
            throw ApiException.badRequest("INVALID_TRANSFER_REFERENCE", "Transfer reference is required");
        }
        if (senderId.equals(receiverId)) {
            throw ApiException.badRequest("SELF_TRANSFER", "Cannot transfer to yourself");
        }

        Map<Long, Wallet> wallets = walletRepository.findByUserIdsForUpdate(
                        List.of(senderId, receiverId)).stream()
                .collect(Collectors.toMap(Wallet::getUserId, Function.identity()));
        Wallet sender = wallets.get(senderId);
        Wallet receiver = wallets.get(receiverId);
        if (sender == null || receiver == null) {
            throw ApiException.notFound("Wallet not found");
        }

        if (!sender.isActive() || !receiver.isActive()) {
            throw ApiException.badRequest("WALLET_FROZEN", "A wallet in this transfer is frozen");
        }
        if (!sender.hasSufficientBalance(amount)) {
            throw ApiException.badRequest("INSUFFICIENT_BALANCE",
                    "Balance " + sender.getBalance() + " is less than " + amount);
        }

        sender.debit(amount);
        receiver.credit(amount);
        journalService.recordTransfer(sender.getId(), receiver.getId(), amount, sourceId);
        journalService.updateWalletProjection(sender.getId(), sender.getBalance());
        journalService.updateWalletProjection(receiver.getId(), receiver.getBalance());
    }

    public Wallet getByUserId(Long userId) {
        return walletRepository.findByUserId(userId)
                .orElseThrow(() -> ApiException.notFound("Wallet not found"));
    }

    public void validateCreditAllowed(Long userId) {
        Wallet wallet = getByUserId(userId);
        if (!wallet.isActive()) {
            throw ApiException.badRequest("WALLET_FROZEN", "Wallet is frozen");
        }
    }

    private void validateAmount(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0 || amount.scale() > 2) {
            throw ApiException.badRequest("INVALID_AMOUNT", "Amount must be positive with at most two decimal places");
        }
    }
}
