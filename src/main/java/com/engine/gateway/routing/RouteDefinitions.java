package com.engine.gateway.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.cloud.gateway.filter.FilterDefinition;
import org.springframework.cloud.gateway.handler.predicate.PredicateDefinition;

import java.util.ArrayList;
import java.util.List;

/**
 * Parses the predicate and filter lists stored with a route. Each element may be the
 * shorthand string form ({@code "Path=/api/**"}) or the expanded object form
 * ({@code {"name":"Path","args":{"pattern":"/api/**"}}}).
 */
public final class RouteDefinitions {

    private RouteDefinitions() { }

    public static List<PredicateDefinition> predicates(ObjectMapper mapper, String json) {
        List<PredicateDefinition> out = new ArrayList<>();
        for (JsonNode node : array(mapper, json)) {
            out.add(node.isTextual()
                    ? new PredicateDefinition(node.asText())
                    : mapper.convertValue(node, PredicateDefinition.class));
        }
        return out;
    }

    public static List<FilterDefinition> filters(ObjectMapper mapper, String json) {
        List<FilterDefinition> out = new ArrayList<>();
        for (JsonNode node : array(mapper, json)) {
            out.add(node.isTextual()
                    ? new FilterDefinition(node.asText())
                    : mapper.convertValue(node, FilterDefinition.class));
        }
        return out;
    }

    private static Iterable<JsonNode> array(ObjectMapper mapper, String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = mapper.readTree(json);
            if (!node.isArray()) {
                throw new IllegalArgumentException("expected a JSON array");
            }
            return node;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("invalid JSON: " + e.getMessage(), e);
        }
    }
}
