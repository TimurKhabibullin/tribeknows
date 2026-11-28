package com.example.orders.messaging;

import com.example.orders.domain.Order;
import lombok.RequiredArgsConstructor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/** Публикация событий заказа в топик {@code orders.order-events}; ключ — идентификатор заказа. */
@Component
@RequiredArgsConstructor
public class OrderEventPublisher {
    public static final String TOPIC = "orders.order-events";

    private final KafkaTemplate<String, OrderEvent> kafka;

    public void orderCreated(Order order) {
        send(order, "CREATED");
    }

    public void orderPaid(Order order) {
        send(order, "PAID");
    }

    public void orderCancelled(Order order) {
        send(order, "CANCELLED");
    }

    private void send(Order order, String type) {
        kafka.send(TOPIC, order.getId().toString(), new OrderEvent(order.getId(), type, order.getTotal()));
    }

    public record OrderEvent(java.util.UUID orderId, String type, java.math.BigDecimal total) {
    }
}
