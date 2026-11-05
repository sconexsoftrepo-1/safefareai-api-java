package com.safefare.fleet.vendor;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * A tenant's vendor account. The secret key is never stored here: {@code secret_ref} names where it is
 * kept (currently {@code env:VARIABLE_NAME}).
 */
@Entity
@Table(name = "vendor_accounts")
public class VendorAccount {

    public static final String ACTIVE = "ACTIVE";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(name = "base_url", nullable = false, length = 300)
    private String baseUrl;

    @Column(name = "api_version", nullable = false, length = 10)
    private String apiVersion;

    @Column(name = "secret_ref", nullable = false, length = 300)
    private String secretRef;

    @Column(name = "vendor_user_id")
    private Long vendorUserId;

    @Column(nullable = false, length = 20)
    private String status;

    @Column(name = "positions_interval_sec", nullable = false)
    private short positionsIntervalSec;

    @Column(name = "alarms_interval_sec", nullable = false)
    private short alarmsIntervalSec;

    @Column(name = "max_requests_per_min", nullable = false)
    private short maxRequestsPerMin;

    @Column(name = "last_ok_at")
    private Instant lastOkAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected VendorAccount() {
    }

    public Long getId() { return id; }
    public Long getTenantId() { return tenantId; }
    public String getBaseUrl() { return baseUrl; }
    public String getApiVersion() { return apiVersion; }
    public String getSecretRef() { return secretRef; }
    public String getStatus() { return status; }
}
