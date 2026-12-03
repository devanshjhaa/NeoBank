package com.neobank.premium.controller;

import com.neobank.common.exception.ApiException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/premium")
public class PremiumController {

    @PostMapping("/upgrade")
    @PreAuthorize("hasRole('USER')")
    public void upgrade() {
        throw ApiException.gone("PREMIUM_PURCHASE_RETIRED", "Premium purchases are unavailable until payment verification is implemented");
    }
}
