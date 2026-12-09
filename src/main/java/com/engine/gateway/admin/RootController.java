package com.engine.gateway.admin;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Answers the bare gateway address (opened in a browser) with what it is and how to use it,
 * instead of an error page. Every other path is routed as usual.
 */
@RestController
public class RootController {

    @GetMapping("/")
    public Map<String, Object> root() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("service", "engine gateway");
        body.put("status", "running");
        body.put("usage", "Send requests to a route path with your client key in the X-Client-Id header");
        body.put("example", "curl.exe \"<this address>/posts/1\" -H \"X-Client-Id: <client key>\"");
        body.put("routes", new String[] {"/shop/**", "/posts/**", "/quotes/**", "/api/breeds/**", "/test/**"});
        return body;
    }
}
