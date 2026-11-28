package com.example.orders.messaging;

import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/** Отметка об отгрузке приходит от сервиса delivery. */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShipmentEventsListener {
    private final OrderRepository orders;

    @Transactional
    @KafkaListener(topics = "delivery.shipment-events", groupId = "shop-orders")
    public void onShipment(ShipmentEvent event) {
        orders.findById(event.orderId()).ifPresentOrElse(
                order -> order.setStatus(OrderStatus.SHIPPED),
                () -> log.warn("Отгрузка для неизвестного заказа {}", event.orderId())
        );
    }

    public record ShipmentEvent(UUID orderId, String trackingNumber) {
    }
}
