package com.neobank.topup.webhook;

public class WebhookProcessingException extends RuntimeException {

    private final String errorCode;
    private final boolean retryable;

    public WebhookProcessingException(String errorCode, boolean retryable) {
        super(errorCode);
        this.errorCode = errorCode;
        this.retryable = retryable;
    }

    public String errorCode() {
        return errorCode;
    }

    public boolean retryable() {
        return retryable;
    }
}
