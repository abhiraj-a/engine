package com.engine.gateway.persistence;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * A registered consumer of the gateway. Only the SHA-256 hash of its API key is stored.
 */
@Table("api_clients")
public class ApiClient {

    @Id
    private UUID id;
    private String clientId;
    private String clientName;
    private String keyHash;
    private String keyPrefix;
    /** Relative share of an overloaded route's capacity (weighted max-min fairness). */
    private Double weight;
    /** Plan quota: sustained requests per second across all routes; null means unlimited. */
    private Double quotaRps;
    /** Plan quota: burst size; defaults to one second of quotaRps. */
    private Double quotaBurst;
    @Column("is_suspended")
    private boolean suspended;
    private Instant createdAt;

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public String getClientId() { return clientId; }
    public void setClientId(String clientId) { this.clientId = clientId; }
    public String getClientName() { return clientName; }
    public void setClientName(String clientName) { this.clientName = clientName; }
    public String getKeyHash() { return keyHash; }
    public void setKeyHash(String keyHash) { this.keyHash = keyHash; }
    public String getKeyPrefix() { return keyPrefix; }
    public void setKeyPrefix(String keyPrefix) { this.keyPrefix = keyPrefix; }
    public double getWeight() { return weight == null || weight <= 0 ? 1.0 : weight; }
    public void setWeight(Double weight) { this.weight = weight; }
    public Double getQuotaRps() { return quotaRps; }
    public void setQuotaRps(Double quotaRps) { this.quotaRps = quotaRps; }
    public Double getQuotaBurst() { return quotaBurst; }
    public void setQuotaBurst(Double quotaBurst) { this.quotaBurst = quotaBurst; }
    public boolean isSuspended() { return suspended; }
    public void setSuspended(boolean suspended) { this.suspended = suspended; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
