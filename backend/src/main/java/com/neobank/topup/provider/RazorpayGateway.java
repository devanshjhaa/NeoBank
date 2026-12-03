package com.neobank.topup.provider;

import java.util.UUID;

public interface RazorpayGateway {

    boolean isEnabled();

    String publicKeyId();

    Order createOrder(long amountPaise, String currency, String receipt, UUID intentId);

    Payment fetchPayment(String paymentId);

    record Order(String id, long amountPaise, String currency, String status) {
    }

    record Payment(
            String id,
            String orderId,
            long amountPaise,
            String currency,
            String status,
            boolean captured) {
    }
}
