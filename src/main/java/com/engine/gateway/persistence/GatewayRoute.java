package com.engine.gateway.persistence;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import java.util.UUID;

@Table("gateway_routes")
public class GatewayRoute {

    @Id
    private UUID id;
    private String routeId;
    private String uri;
    private String predicatesJson;
    private String filtersJson;
    private int routeOrder;
    @Column("is_active")
    private boolean active = true;
    private String ownerId;
    private String lbStrategy;
    private String admissionMode;
    private Double maxRps;

    public UUID getId() { return id; }
    public void setId(UUID id) { this.id = id; }
    public String getRouteId() { return routeId; }
    public void setRouteId(String routeId) { this.routeId = routeId; }
    public String getUri() { return uri; }
    public void setUri(String uri) { this.uri = uri; }
    public String getPredicatesJson() { return predicatesJson; }
    public void setPredicatesJson(String predicatesJson) { this.predicatesJson = predicatesJson; }
    public String getFiltersJson() { return filtersJson; }
    public void setFiltersJson(String filtersJson) { this.filtersJson = filtersJson; }
    public int getRouteOrder() { return routeOrder; }
    public void setRouteOrder(int routeOrder) { this.routeOrder = routeOrder; }
    public boolean isActive() { return active; }
    public void setActive(boolean active) { this.active = active; }
    public String getOwnerId() { return ownerId; }
    public void setOwnerId(String ownerId) { this.ownerId = ownerId; }
    public String getLbStrategy() { return lbStrategy; }
    public void setLbStrategy(String lbStrategy) { this.lbStrategy = lbStrategy; }
    public String getAdmissionMode() { return admissionMode; }
    public void setAdmissionMode(String admissionMode) { this.admissionMode = admissionMode; }
    public Double getMaxRps() { return maxRps; }
    public void setMaxRps(Double maxRps) { this.maxRps = maxRps; }
}
