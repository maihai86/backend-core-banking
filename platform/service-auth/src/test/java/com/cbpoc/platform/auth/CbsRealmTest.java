package com.cbpoc.platform.auth;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** Imports the real docker/keycloak/cbs-realm.json, so a wrong scope or audience mapper fails here. */
class CbsRealmTest {

    static final GenericContainer<?> KEYCLOAK = new GenericContainer<>("quay.io/keycloak/keycloak:26.0.7")
            .withCommand("start-dev", "--import-realm")
            .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../../docker/keycloak/cbs-realm.json")),
                    "/opt/keycloak/data/import/cbs-realm.json")
            .withExposedPorts(8080)
            .waitingFor(Wait.forLogMessage(".*started in.*", 1).withStartupTimeout(Duration.ofMinutes(3)));

    static String tokenUri;

    @BeforeAll
    static void start() {
        KEYCLOAK.start();
        tokenUri = "http://%s:%d/realms/cbs/protocol/openid-connect/token"
                .formatted(KEYCLOAK.getHost(), KEYCLOAK.getMappedPort(8080));
    }

    @AfterAll
    static void stop() {
        KEYCLOAK.stop();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> claims(String token) {
        return JsonMapper.builder().build().readValue(Base64.getUrlDecoder().decode(token.split("\\.")[1]), Map.class);
    }

    static List<Object> audiences(Map<String, Object> claims) {
        return claims.get("aud") instanceof List<?> l ? List.copyOf(l) : List.of(claims.get("aud"));
    }

    static List<String> authorizationHeaders(String client, int calls) {
        var seen = new ArrayList<String>();
        var http = RestClient.builder()
                .requestInterceptor(ServiceTokens.clientCredentials(tokenUri, client, client))
                .requestInterceptor((request, body, execution) -> {
                    seen.add(request.getHeaders().getFirst("Authorization"));
                    return new MockClientHttpResponse(new byte[0], HttpStatus.OK);
                })
                .build();
        for (int i = 0; i < calls; i++) {
            http.get().uri("http://ledger/any").retrieve().toBodilessEntity();
        }
        return seen;
    }

    static void assertServiceToken(String client, String scope, String audience) {
        var headers = authorizationHeaders(client, 2);
        assertThat(headers.get(0)).startsWith("Bearer ").isEqualTo(headers.get(1)); // cached
        var claims = claims(headers.get(0).substring(7));
        assertThat(claims.get("azp")).isEqualTo(client);
        assertThat(((String) claims.get("scope")).split(" ")).containsExactlyInAnyOrder(scope.split(" "));
        assertThat(audiences(claims)).containsExactly(audience);
    }

    @Test
    void eachServiceGetsOnlyItsOwnScopeAndAudience() {
        assertServiceToken("payment-service", "ledger:post", "ledger");
        assertServiceToken("account-service", "ledger:accounts", "ledger");
        assertServiceToken("rail-simulator", "payment:inbound payment:rail-callback", "payment-service");
        assertServiceToken("eod-recon-service", "ledger:post ledger:eod", "ledger");
        assertServiceToken("eod-operator", "eod:run recon:statement", "eod-recon-service");
        assertServiceToken("recon-reader", "payment:recon", "payment-service");
    }

    static Map<String, Object> userClaims(String client, String user) {
        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "password");
        form.add("client_id", client);
        form.add("username", user);
        form.add("password", user);
        Map<?, ?> response = RestClient.create().post().uri(tokenUri)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).retrieve().body(Map.class);
        return claims((String) response.get("access_token"));
    }

    /** Same client for everybody: the role of the person decides which scope the token gets. */
    @Test
    void onlyApproversGetTheApproveScope() {
        assertThat(userClaims("ops-console", "olga").get("scope")).isEqualTo("recon:propose");
        assertThat(userClaims("ops-console", "oscar").get("scope")).isEqualTo("recon:approve");
        assertThat(((String) userClaims("ops-console", "otto").get("scope")).split(" "))
                .containsExactlyInAnyOrder("recon:propose", "recon:approve");
        assertThat(userClaims("ops-console", "alice").get("scope")).isEqualTo("");
    }

    @Test
    void channelTokenCarriesTheUserIdAndCannotReachTheLedger() {
        var claims = userClaims("channel-demo", "alice");
        assertThat(claims.get("sub")).isEqualTo("a11ce000-0000-4000-8000-000000000001");
        assertThat(claims.get("scope")).isEqualTo("payment:create");
        assertThat(audiences(claims)).containsExactly("payment-service");
    }
}
