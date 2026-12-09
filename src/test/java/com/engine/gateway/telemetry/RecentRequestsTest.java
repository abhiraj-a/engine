package com.engine.gateway.telemetry;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RecentRequestsTest {

    @Test
    void returnsOnlyNewerEntriesInOrder() {
        RecentRequests r = new RecentRequests();
        for (int i = 0; i < 5; i++) {
            r.add(i, "GET", "/p/" + i, "route", "client", 200, "ok", "server-1", 3, "10.0.0.1");
        }
        List<RecentRequests.Entry> after = r.after(3);
        assertThat(after).extracting(RecentRequests.Entry::id).containsExactly(4L, 5L);
        assertThat(r.after(5)).isEmpty();
    }

    @Test
    void keepsOnlyTheNewestEntries() {
        RecentRequests r = new RecentRequests();
        for (int i = 0; i < RecentRequests.CAPACITY + 10; i++) {
            r.add(i, "GET", "/", "route", "client", 200, "ok", null, 1, "-");
        }
        List<RecentRequests.Entry> all = r.after(0);
        assertThat(all).hasSizeLessThanOrEqualTo(1000);
        assertThat(all.get(all.size() - 1).id()).isEqualTo(RecentRequests.CAPACITY + 10L);
    }

    @Test
    void labelsDemoServersAndPublicHosts() {
        assertThat(RecentRequests.serverLabel("http://backend-2:9000")).isEqualTo("server-2");
        assertThat(RecentRequests.serverLabel("https://jsonplaceholder.typicode.com")).isEqualTo("jsonplaceholder.typicode.com");
        assertThat(RecentRequests.serverLabel("https://httpbin.org/anything")).isEqualTo("httpbin.org");
        assertThat(RecentRequests.serverLabel(null)).isNull();
    }
}
