package com.example.orders.service;

import com.example.orders.api.dto.CreateOrderRequest;
import com.example.orders.api.dto.OrderResponse;
import com.example.orders.client.PaymentClient;
import com.example.orders.domain.Order;
import com.example.orders.domain.OrderRepository;
import com.example.orders.error.OrderNotFoundException;
import com.example.orders.messaging.OrderEventPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * Сценарии заказа: создание, оплата, отмена. Транзакция — на уровне методов сервиса;
 * события в Kafka публикуются после фиксации транзакции.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderService {
    private final OrderRepository orders;
    private final OrderMapper mapper;
    private final PaymentClient payments;
    private final OrderEventPublisher events;

    @Transactional
    public OrderResponse create(CreateOrderRequest request) {
        Order order = new Order();
        order.setId(UUID.randomUUID());
        order.setCustomerId(request.customerId());
        request.items().forEach(item -> order.addItem(mapper.toItem(item)));
        orders.save(order);
        events.orderCreated(order);
        log.info("Создан заказ {} на сумму {}", order.getId(), order.getTotal());
        return mapper.toResponse(order);
    }

    @Transactional(readOnly = true)
    public OrderResponse get(UUID id) {
        return orders.findById(id).map(mapper::toResponse).orElseThrow(() -> new OrderNotFoundException(id));
    }

    @Transactional(readOnly = true)
    public List<OrderResponse> forCustomer(UUID customerId) {
        return orders.findByCustomerIdOrderByCreatedAtDesc(customerId).stream().map(mapper::toResponse).toList();
    }

    /** Резервирует оплату в сервисе payments и переводит заказ в статус PAID. */
    @Transactional
    public OrderResponse pay(UUID id) {
        Order order = orders.findById(id).orElseThrow(() -> new OrderNotFoundException(id));
        var payment = payments.reserve(new PaymentClient.ReserveRequest(order.getId(), order.getTotal()));
        if (!payment.approved()) {
            throw new IllegalStateException("Платёж отклонён: " + payment.reason());
        }
        order.markPaid();
        events.orderPaid(order);
        return mapper.toResponse(order);
    }

    @Transactional
    public void cancel(UUID id) {
        Order order = orders.findById(id).orElseThrow(() -> new OrderNotFoundException(id));
        order.cancel();
        events.orderCancelled(order);
    }
}
