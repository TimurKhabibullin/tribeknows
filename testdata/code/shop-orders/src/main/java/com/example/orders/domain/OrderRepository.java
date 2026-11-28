package com.example.orders.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<Order, UUID> {
    List<Order> findByCustomerIdOrderByCreatedAtDesc(UUID customerId);

    @Query("select o from Order o where o.status = com.example.orders.domain.OrderStatus.NEW and o.createdAt < :before")
    List<Order> findStaleNew(java.time.Instant before);
}
