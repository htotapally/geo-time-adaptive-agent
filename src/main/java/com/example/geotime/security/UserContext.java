package com.example.geotime.security;

import java.util.Set;

public record UserContext(String userId, String username, Set<String> roles) {

    public static UserContext anonymous() {
        return new UserContext("anonymous", "anonymous", Set.of());
    }
}
