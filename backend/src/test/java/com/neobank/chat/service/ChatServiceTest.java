package com.neobank.chat.service;

import com.neobank.bankaccount.repository.BankAccountRepository;
import com.neobank.chat.dto.ChatResponse;
import com.neobank.common.exception.ApiException;
import com.neobank.ledger.repository.LedgerRepository;
import com.neobank.transfer.service.TransferService;
import com.neobank.user.repository.UserRepository;
import com.neobank.wallet.service.WalletService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatServiceTest {

    @Test
    void repeatedTransferConfirmationReusesTheSameIdempotencyKey() {
        TransferService transferService = mock(TransferService.class);
        ChatService chatService = newChatService(transferService);
        ChatResponse.ActionParams params = new ChatResponse.ActionParams(
                42L, "12.34", null, "chat-transfer-key");

        chatService.confirmAction(7L, "TRANSFER", params);
        chatService.confirmAction(7L, "TRANSFER", params);

        verify(transferService, times(2)).transfer(
                7L, 42L, new BigDecimal("12.34"), "chat-transfer-key");
    }

    @Test
    void transferConflictsRemainApiErrorsForSafeClientRetryHandling() {
        TransferService transferService = mock(TransferService.class);
        ChatService chatService = newChatService(transferService);
        ChatResponse.ActionParams params = new ChatResponse.ActionParams(
                42L, "12.34", null, "chat-transfer-key");
        ApiException conflict = ApiException.conflict("IDEMPOTENCY_KEY_REUSED", "Request mismatch");
        when(transferService.transfer(
                7L, 42L, new BigDecimal("12.34"), "chat-transfer-key"))
                .thenThrow(conflict);

        assertThatThrownBy(() -> chatService.confirmAction(7L, "TRANSFER", params))
                .isSameAs(conflict);
    }

    private static ChatService newChatService(TransferService transferService) {
        return new ChatService(
                mock(WalletService.class),
                transferService,
                mock(LedgerRepository.class),
                mock(UserRepository.class),
                mock(BankAccountRepository.class));
    }
}
