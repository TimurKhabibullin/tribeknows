package com.example.orders.service;

import com.example.orders.api.dto.CreateOrderRequest;
import com.example.orders.client.PaymentClient;
import com.example.orders.domain.Order;
import com.example.orders.domain.OrderRepository;
import com.example.orders.domain.OrderStatus;
import com.example.orders.messaging.OrderEventPublisher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mapstruct.factory.Mappers;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {
    @Mock
    OrderRepository orders;
    @Mock
    PaymentClient payments;
    @Mock
    OrderEventPublisher events;
    @Spy
    OrderMapper mapper = Mappers.getMapper(OrderMapper.class);
    @InjectMocks
    OrderService service;

    @Test
    void createCalculatesTotalAndPublishesEvent() {
        var request = new CreateOrderRequest(UUID.randomUUID(), List.of(new CreateOrderRequest.Item("SKU-1", 2, new BigDecimal("10.00"))));

        var response = service.create(request);

        assertThat(response.total()).isEqualByComparingTo("20.00");
        verify(events).orderCreated(any(Order.class));
    }

    @Test
    void payRejectedByPaymentsKeepsOrderNew() {
        var order = new Order();
        order.setId(UUID.randomUUID());
        when(orders.findById(order.getId())).thenReturn(Optional.of(order));
        when(payments.reserve(any())).thenReturn(new PaymentClient.ReserveResponse(false, "limit"));

        assertThatThrownBy(() -> service.pay(order.getId())).isInstanceOf(IllegalStateException.class);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.NEW);
    }
}
