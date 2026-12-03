package com.neobank.topup.webhook;

import com.neobank.common.exception.ApiException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/webhooks/topup")
public class TopupWebhookController {

    @PostMapping("/confirm")
    public void confirmTopup() {
        throw ApiException.gone("TOPUP_WEBHOOK_RETIRED", "Top-up webhook processing is unavailable until provider verification is implemented");
    }
}
