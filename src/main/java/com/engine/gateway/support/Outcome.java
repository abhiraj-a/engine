package com.engine.gateway.support;

/**
 * How the gateway disposed of a request. Used as a metric tag and in the access log.
 */
public enum Outcome {
    FORWARDED,
    UNAUTHORIZED,
    FORBIDDEN,
    QUOTA_EXCEEDED,
    SHED,
    CIRCUIT_OPEN,
    UPSTREAM_ERROR,
    UPSTREAM_TIMEOUT,
    NO_ROUTE;

    public String tag() {
        return name().toLowerCase();
    }
}
