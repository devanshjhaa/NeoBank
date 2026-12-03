package com.neobank.payout.webhook;

import com.neobank.common.exception.ApiException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/webhooks/payout")
public class PayoutWebhookController {

    @PostMapping("/success")
    public void success() {
        throw ApiException.gone(
                "PAYOUT_WEBHOOK_RETIRED",
                "Payout callbacks are unavailable until provider event verification is implemented");
    }

    @PostMapping("/fail")
    public void fail() {
        throw ApiException.gone(
                "PAYOUT_WEBHOOK_RETIRED",
                "Payout callbacks are unavailable until provider event verification is implemented");
    }
}
