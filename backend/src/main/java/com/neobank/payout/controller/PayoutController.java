package com.neobank.payout.controller;

import com.neobank.common.exception.ApiException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/payout")
@PreAuthorize("hasRole('USER')")
public class PayoutController {

    @PostMapping
    public void requestPayout() {
        throw ApiException.gone(
                "PAYOUT_FLOW_RETIRED",
                "Payout requests are unavailable until provider submission and status reconciliation are implemented");
    }
}
