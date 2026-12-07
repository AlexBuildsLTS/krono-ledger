package com.kronoledger.webhook;

public enum WebhookDeliveryStatus {
    PENDING,
    DELIVERED,
    RETRYING,
    DEAD_LETTERED
}
