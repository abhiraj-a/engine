package com.engine.gateway.security;

import com.engine.gateway.persistence.ApiClient;

/**
 * The authenticated caller of a proxied request, as cached on the request path.
 */
public record ClientIdentity(String clientId, String name, double weight,
                             Double quotaRps, Double quotaBurst, boolean suspended) {

    public static final String ANONYMOUS_ID = "anonymous";

    public static ClientIdentity of(ApiClient client) {
        return new ClientIdentity(client.getClientId(), client.getClientName(), client.getWeight(),
                client.getQuotaRps(), client.getQuotaBurst(), client.isSuspended());
    }

    public static ClientIdentity anonymous(double weight) {
        return new ClientIdentity(ANONYMOUS_ID, "anonymous", weight, null, null, false);
    }
}
