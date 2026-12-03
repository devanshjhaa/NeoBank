package com.neobank.topup.controller;

import com.neobank.common.exception.ApiException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/topup")
@PreAuthorize("hasRole('USER')")
public class TopupController {

    @PostMapping("/confirm")
    public void confirm() {
        throw ApiException.gone("TOPUP_FLOW_RETIRED", "Top-up confirmation is unavailable until provider verification is implemented");
    }
}
