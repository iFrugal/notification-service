package com.lazydevs.notification.api.routing;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Small copy helpers shared by the routing value types. */
final class RoutingValues {

    private RoutingValues() {
    }

    static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    static String requireText(String value, String name) {
        if (!hasText(value)) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    /**
     * An unmodifiable, insertion-ordered copy that, unlike {@code Map.copyOf},
     * keeps {@code null} values: JSON payloads carry them.
     */
    static <K, V> Map<K, V> copy(Map<K, V> map) {
        return map == null || map.isEmpty() ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(map));
    }

    static <T> List<T> copy(List<T> list) {
        return list == null || list.isEmpty() ? List.of() : List.copyOf(list);
    }
}
