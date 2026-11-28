package com.example.orders.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import java.math.BigDecimal;
import java.util.UUID;

/** Клиент сервиса payments. Адрес — в настройке {@code clients.payments.url}. */
@FeignClient(name = "payments", url = "${clients.payments.url}")
public interface PaymentClient {
    @PostMapping("/api/v1/payments/reserve")
    ReserveResponse reserve(@RequestBody ReserveRequest request);

    record ReserveRequest(UUID orderId, BigDecimal amount) {
    }

    record ReserveResponse(boolean approved, String reason) {
    }
}
