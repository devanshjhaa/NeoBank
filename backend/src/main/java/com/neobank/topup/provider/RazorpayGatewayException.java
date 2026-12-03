package com.neobank.topup.provider;

public class RazorpayGatewayException extends RuntimeException {

    public RazorpayGatewayException(String message) {
        super(message);
    }

    public RazorpayGatewayException(String message, Throwable cause) {
        super(message, cause);
    }
}
