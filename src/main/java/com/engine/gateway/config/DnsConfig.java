package com.engine.gateway.config;

import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;

/**
 * Keeps resolved backend addresses for at most a few seconds. Container platforms give a
 * restarted service a new IP under the same name; with the resolver's default cache (it
 * honours DNS TTLs of up to 10 minutes) the gateway would keep sending requests and health
 * probes to an address that now belongs to another container. Pooled forwarding connections
 * are also recycled (see the httpclient.pool settings in application.properties) so that
 * one opened just before a restart cannot pin the wrong container either.
 */
@Configuration
public class DnsConfig {

    public static final Duration MAX_DNS_CACHE = Duration.ofSeconds(5);

    /** Applies the short DNS cache to any reactor-netty client. */
    public static HttpClient shortDnsCache(HttpClient client) {
        return client.resolver(spec -> spec.cacheMaxTimeToLive(MAX_DNS_CACHE));
    }

    /** The client Spring Cloud Gateway uses to forward requests. */
    @Bean
    public HttpClientCustomizer shortDnsCacheForRouting() {
        return DnsConfig::shortDnsCache;
    }
}
