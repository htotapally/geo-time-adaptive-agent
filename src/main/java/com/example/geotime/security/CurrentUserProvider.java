package com.example.geotime.security;

import io.opentelemetry.api.trace.Span;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

@Component
public class CurrentUserProvider {

    public UserContext currentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken jwtAuth) {
            Jwt jwt = jwtAuth.getToken();
            String subject = jwt.getSubject();
            String userId = (subject != null && !subject.isBlank()) ? subject : "anonymous";
            String preferredUsername = jwt.getClaimAsString("preferred_username");
            if (preferredUsername == null || preferredUsername.isBlank()) {
                preferredUsername = userId;
            }
            Set<String> roles = new HashSet<>();
            Map<String, Object> realmAccess = jwt.getClaimAsMap("realm_access");
            if (realmAccess != null && realmAccess.containsKey("roles")) {
                Object rolesObj = realmAccess.get("roles");
                if (rolesObj instanceof Iterable<?> iterable) {
                    for (Object role : iterable) {
                        if (role != null) {
                            roles.add(role.toString());
                        }
                    }
                }
            }
            Span.current().setAttribute("enduser.id", userId);
            return new UserContext(userId, preferredUsername, roles);
        }
        return UserContext.anonymous();
    }
}
