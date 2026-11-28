package com.example.orders.api;

import com.example.orders.api.dto.OrderResponse;
import com.example.orders.domain.OrderStatus;
import com.example.orders.error.OrderNotFoundException;
import com.example.orders.service.OrderService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(OrderController.class)
class OrderControllerTest {
    @Autowired
    MockMvc mvc;
    @MockitoBean
    OrderService service;

    @Test
    void getReturnsOrder() throws Exception {
        var id = UUID.randomUUID();
        when(service.get(id)).thenReturn(new OrderResponse(id, UUID.randomUUID(), OrderStatus.PAID, BigDecimal.TEN, Instant.now()));

        mvc.perform(get("/api/v1/orders/{id}", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAID"));
    }

    @Test
    void unknownOrderIs404() throws Exception {
        var id = UUID.randomUUID();
        when(service.get(id)).thenThrow(new OrderNotFoundException(id));

        mvc.perform(get("/api/v1/orders/{id}", id)).andExpect(status().isNotFound());
    }
}
