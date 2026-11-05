package com.safefare.fleet.audit;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Nationalized;

import java.time.Instant;

/**
 * Append-only audit row. The table's primary key is (id, occurred_at); {@code id} is an IDENTITY
 * and unique on its own, so it is mapped as the entity identifier.
 */
@Entity
@Table(name = "audit_log")
public class AuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id")
    private Long tenantId;

    @Column(name = "actor_user_id")
    private Long actorUserId;

    @Column(nullable = false, length = 60)
    private String action;

    @Column(name = "entity_type", length = 40)
    private String entityType;

    @Column(name = "entity_id", length = 60)
    private String entityId;

    @Nationalized
    @Column(name = "before_data", columnDefinition = "nvarchar(max)")
    private String beforeData;

    @Nationalized
    @Column(name = "after_data", columnDefinition = "nvarchar(max)")
    private String afterData;

    @Column(name = "ip_address", length = 45)
    private String ipAddress;

    @Column(name = "user_agent", length = 300)
    private String userAgent;

    @Column(name = "request_id", length = 64)
    private String requestId;

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    protected AuditLog() {
    }

    AuditLog(Long tenantId, Long actorUserId, String action, String entityType, String entityId,
             String beforeData, String afterData, String ipAddress, String userAgent, String requestId,
             Instant occurredAt) {
        this.tenantId = tenantId;
        this.actorUserId = actorUserId;
        this.action = action;
        this.entityType = entityType;
        this.entityId = entityId;
        this.beforeData = beforeData;
        this.afterData = afterData;
        this.ipAddress = ipAddress;
        this.userAgent = userAgent;
        this.requestId = requestId;
        this.occurredAt = occurredAt;
    }

    public Long getId() { return id; }
    public String getAction() { return action; }
    public String getEntityId() { return entityId; }
}
