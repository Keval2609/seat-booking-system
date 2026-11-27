package com.dev.seatbooking.service;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

@Service
public class HoldExpirySweeper {

    private static final int BATCH_SIZE = 100;

    private final JdbcClient jdbc;
    private final TransactionTemplate txTemplate;

    public HoldExpirySweeper(JdbcClient jdbc, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.txTemplate = new TransactionTemplate(txManager);
    }

    @Scheduled(fixedDelayString = "${booking.sweeper.interval-ms:30000}")
    public void sweep() {
        while (expireBatch() == BATCH_SIZE) {
            // Drain all overdue holds in bounded batches
        }
    }

    public int expireBatch() {
        Integer count = txTemplate.execute(status -> {
            List<Long> expiredIds = jdbc.sql("""
                    UPDATE holds
                    SET status = 'EXPIRED'
                    WHERE id IN (
                        SELECT id FROM holds
                        WHERE status = 'ACTIVE'
                          AND expires_at <= clock_timestamp()
                        ORDER BY id
                        LIMIT :limit
                        FOR UPDATE SKIP LOCKED
                    )
                    RETURNING id
                    """)
                    .param("limit", BATCH_SIZE)
                    .query(Long.class)
                    .list();

            if (expiredIds.isEmpty()) {
                return 0;
            }

            jdbc.sql("""
                    UPDATE seats
                    SET status = 'AVAILABLE', hold_id = NULL, version = version + 1
                    WHERE hold_id IN (:ids) AND status = 'HELD'
                    """)
                    .param("ids", expiredIds)
                    .update();

            return expiredIds.size();
        });
        return count == null ? 0 : count;
    }
}
