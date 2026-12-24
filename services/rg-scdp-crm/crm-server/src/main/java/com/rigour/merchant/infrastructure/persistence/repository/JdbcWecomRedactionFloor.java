package com.rigour.merchant.infrastructure.persistence.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

@Repository
public class JdbcWecomRedactionFloor {
    private final JdbcTemplate db;
    public JdbcWecomRedactionFloor(JdbcTemplate db){this.db=db;}

    // The legacy DTO has no scope key. Persist its tenant-wide floor even before the first lease.
    @Transactional(propagation=Propagation.REQUIRES_NEW)
    public void activate(String tenant){
        db.update("""
                INSERT INTO crm_wecom_read_floor VALUES(?,REPEAT('0',64),UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE cutover_at=cutover_at
                """,tenant);
    }
}
