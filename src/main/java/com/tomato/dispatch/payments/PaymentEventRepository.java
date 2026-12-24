package com.tomato.dispatch.payments;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentEventRepository {

    private final JdbcClient jdbc;

    public PaymentEventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public int insertIfAbsent(String eventId, UUID orderId, BigDecimal amount) {
        return jdbc.sql("""
                INSERT INTO payment_events (id, order_id, amount)
                VALUES (:id, :orderId, :amount)
                ON CONFLICT (id) DO NOTHING
                """)
                .param("id", eventId)
                .param("orderId", orderId)
                .param("amount", amount)
                .update();
    }

    public Optional<BigDecimal> findOrderTotal(UUID orderId) {
        return jdbc.sql("""
                SELECT total
                FROM orders
                WHERE id = :orderId
                """)
                .param("orderId", orderId)
                .query(BigDecimal.class)
                .optional();
    }

    public int markOrderPaid(UUID orderId) {
        return jdbc.sql("""
                UPDATE orders
                SET payment_status = 'PAID', updated_at = now()
                WHERE id = :orderId AND payment_status = 'PENDING'
                """)
                .param("orderId", orderId)
                .update();
    }
}