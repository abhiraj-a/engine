package com.engine.gateway.support;

/**
 * Exchange attribute names shared between the gateway's filters.
 */
public final class RequestAttributes {

    private RequestAttributes() { }

    public static final String CORRELATION_ID = "engine.correlationId";
    public static final String START_NANOS = "engine.startNanos";
    public static final String CLIENT = "engine.client";
    /** Why the gateway answered itself instead of forwarding; see {@link Outcome}. */
    public static final String OUTCOME = "engine.outcome";
    public static final String BACKEND_URL = "engine.backendUrl";

    public static final String HEADER_CORRELATION_ID = "X-Correlation-Id";
    public static final String HEADER_CLIENT = "X-Engine-Client";
    public static final String HEADER_API_KEY = "X-Api-Key";
    public static final String HEADER_BACKEND = "X-Engine-Backend";
}
