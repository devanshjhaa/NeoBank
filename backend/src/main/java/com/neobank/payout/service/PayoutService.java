package com.neobank.payout.service;

import com.neobank.common.exception.ApiException;
import com.neobank.payout.entity.Payout;
import com.neobank.payout.repository.PayoutRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PayoutService {

    private static final Logger log = LoggerFactory.getLogger(PayoutService.class);

    private final PayoutRepository payoutRepository;

    public PayoutService(PayoutRepository payoutRepository) {
        this.payoutRepository = payoutRepository;
    }

    @Transactional
    public void markUnknown(Long payoutId) {
        Payout payout = payoutRepository.findById(payoutId)
                .orElseThrow(() -> ApiException.notFound("Payout not found: " + payoutId));

        if (!"PROCESSING".equals(payout.getStatus())) {
            log.warn("markUnknown skipped — payout {} already in state {}",
                    payoutId, payout.getStatus());
            return;
        }

        payout.markUnknown();
        log.warn("Payout id={} moved to UNKNOWN; no wallet credit was issued", payoutId);
    }
}
