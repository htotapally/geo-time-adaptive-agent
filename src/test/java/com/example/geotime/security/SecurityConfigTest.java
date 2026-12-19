package com.example.geotime.security;

import com.example.geotime.config.SecurityConfig;
import com.example.geotime.persistence.AgentCheckpointRepository;
import com.example.geotime.service.CityAliasRagService;
import com.example.geotime.tools.GeoTimeTools;
import com.example.geotime.web.GeoTimeAgentController;
import com.example.geotime.web.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = GeoTimeAgentController.class)
@Import({SecurityConfig.class, CurrentUserProvider.class, GlobalExceptionHandler.class})
class SecurityConfigTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CurrentUserProvider currentUserProvider;

    @MockitoBean
    private JwtDecoder jwtDecoder;

    @MockitoBean
    private ChatClient.Builder chatClientBuilder;

    @MockitoBean
    private GeoTimeTools geoTimeTools;

    @MockitoBean
    private CityAliasRagService cityAliasRagService;

    @MockitoBean
    private AgentCheckpointRepository agentCheckpointRepository;

    @Test
    void unauthenticatedQueryReturns401ProblemDetail() throws Exception {
        mockMvc.perform(post("/api/geo-time/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"Richmond, VA\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
    }

    @Test
    void authenticatedJwtExtractsTenantUserContext() {
        Jwt sampleJwt = Jwt.withTokenValue("mock-token")
                .header("alg", "RS256")
                .subject("user-123")
                .claim("preferred_username", "alice")
                .claim("realm_access", Map.of("roles", List.of("GEO_ANALYST")))
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300))
                .build();

        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(sampleJwt));
        try {
            UserContext ctx = currentUserProvider.currentUser();
            assertThat(ctx.userId()).isEqualTo("user-123");
            assertThat(ctx.username()).isEqualTo("alice");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
