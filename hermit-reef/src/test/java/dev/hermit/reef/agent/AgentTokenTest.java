package dev.hermit.reef.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.hermit.common.pkg.CrabLease;
import dev.hermit.reef.conch.SigningKeyStore;
import dev.hermit.reef.config.ReefProperties;
import dev.hermit.reef.security.AgentAccessFilter;
import dev.hermit.reef.testsupport.ReefTestConfig;
import dev.hermit.reef.testsupport.TestDataDirs;
import java.net.URI;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
        "hermit.reef.agent-token=" + AgentTokenTest.TOKEN,
        "hermit.reef.latest-crab-version=1.2.3",
        "hermit.reef.crab-download-url=https://example.invalid/crab.jar"
})
@AutoConfigureMockMvc
@Import(ReefTestConfig.class)
class AgentTokenTest {

    static final String TOKEN = "agent-token-test-value";
    private static final String INSTANCE = "123e4567-e89b-12d3-a456-426614174000";

    @DynamicPropertySource
    static void dataDirectory(DynamicPropertyRegistry registry) {
        registry.add("hermit.reef.data-dir", () -> TestDataDirs.create("agent-token").toString());
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ReefProperties properties;

    @Autowired
    SigningKeyStore signingKeys;

    @Autowired
    ObjectMapper objectMapper;

    @Test
    void missingOrInvalidInstanceIs400BeforeTheTokenIsConsidered() throws Exception {
        mockMvc.perform(get("/agent/version").header(AgentAccessFilter.TOKEN_HEADER, TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("INVALID_INPUT"))
                .andExpect(jsonPath("$.data").value(nullValue()));
        mockMvc.perform(get("/agent/version").header(AgentAccessFilter.INSTANCE_HEADER, "not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_INPUT"));
        mockMvc.perform(get("/agent/version").header(AgentAccessFilter.INSTANCE_HEADER, "1-1-1-1-1"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void wrongAndMissingTokensShareOneUnauthorizedBody() throws Exception {
        MvcResult missing = version(null, "trace-agent");
        MvcResult wrong = version("other-token", "trace-agent");
        assertThat(missing.getResponse().getStatus()).isEqualTo(401);
        assertThat(wrong.getResponse().getContentAsString())
                .isEqualTo(missing.getResponse().getContentAsString())
                .contains("\"code\":\"UNAUTHORIZED\"");
    }

    @Test
    void obfuscatedAgentPathsCannotSkipTheAccessCheck() throws Exception {
        assertNotOk(URI.create("http://localhost//agent/version"));
        assertNotOk(URI.create("http://localhost/agent;x=1/version"));
        assertNotOk(URI.create("http://localhost/agent/%2e%2e/api/admin/me"));
    }

    @Test
    void unknownAgentPathStaysJsonAfterTheTokenCheck() throws Exception {
        mockMvc.perform(get("/agent/no-such")
                        .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE)
                        .header(AgentAccessFilter.TOKEN_HEADER, TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"))
                .andExpect(content().string(not(containsString("<div id=\"app\">"))));
        mockMvc.perform(get("/agent")
                        .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE)
                        .header(AgentAccessFilter.TOKEN_HEADER, TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"))
                .andExpect(content().string(not(containsString("<div id=\"app\">"))));
    }

    @Test
    void matchingTokenReturnsTheConfiguredVersion() throws Exception {
        MvcResult result = mockMvc.perform(get("/agent/version")
                        .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE.toUpperCase(Locale.ROOT))
                        .header(AgentAccessFilter.TOKEN_HEADER, TOKEN)
                        .header(CrabLease.NONCE_HEADER, "nonce_ABCDEFGH-12345678")
                        .header("X-Trace-Id", "trace-agent-ok"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.error").value(nullValue()))
                .andExpect(jsonPath("$.traceId").value("trace-agent-ok"))
                .andExpect(jsonPath("$.data.latestVersion").value("1.2.3"))
                .andExpect(jsonPath("$.data.downloadUrl").value("https://example.invalid/crab.jar"))
                .andExpect(jsonPath("$.data.minRequiredVersion").value(nullValue()))
                .andExpect(jsonPath("$.data.offlineGraceHours").value(8))
                .andExpect(jsonPath("$.data.serverTime").isString())
                .andExpect(jsonPath("$.data.leaseSignature").isString())
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
        CrabLease lease = CrabLease.fromJson(data.get("lease"));
        assertThat(lease.instanceId()).isEqualTo(INSTANCE);
        assertThat(lease.offlineGraceHours()).isEqualTo(8);
        assertThat(lease.latestCrabVersion()).isEqualTo("1.2.3");
        assertThat(lease.minCrabVersion()).isNull();
        assertThat(lease.nonce()).isEqualTo("nonce_ABCDEFGH-12345678");
        assertThat(lease.expiresAt()).isEqualTo(lease.issuedAt().plusSeconds(8L * 3600L));
        assertThat(lease.verifyBase64(data.get("leaseSignature").asText(), signingKeys.publicKey())).isTrue();
    }

    @Test
    void missingOrMalformedLeaseNonceIsSignedAsNull() throws Exception {
        for (String nonce : new String[] {null, "short", "has space and \"quotes\" 0123456789"}) {
            var request = get("/agent/version")
                    .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE)
                    .header(AgentAccessFilter.TOKEN_HEADER, TOKEN);
            if (nonce != null) {
                request.header(CrabLease.NONCE_HEADER, nonce);
            }
            MvcResult result = mockMvc.perform(request).andExpect(status().isOk()).andReturn();
            JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
            assertThat(data.get("lease").get("nonce").isNull()).isTrue();
            CrabLease lease = CrabLease.fromJson(data.get("lease"));
            assertThat(lease.nonce()).isNull();
            assertThat(lease.verifyBase64(data.get("leaseSignature").asText(), signingKeys.publicKey())).isTrue();
        }
    }

    @Test
    void nonHttpDownloadUrlIsAbsentFromTheVersionResponse() throws Exception {
        String previous = properties.getCrabDownloadUrl();
        properties.setCrabDownloadUrl("javascript:alert(1)");
        try {
            mockMvc.perform(get("/agent/version")
                            .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE)
                            .header(AgentAccessFilter.TOKEN_HEADER, TOKEN))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.latestVersion").value("1.2.3"))
                    .andExpect(jsonPath("$.data.downloadUrl").value(nullValue()))
                    .andExpect(content().string(not(containsString("javascript:"))));
        } finally {
            properties.setCrabDownloadUrl(previous);
        }
    }

    private void assertNotOk(URI uri) throws Exception {
        int withoutCredentials = mockMvc.perform(get(uri)).andReturn().getResponse().getStatus();
        int tokenWithoutInstance = mockMvc.perform(get(uri).header(AgentAccessFilter.TOKEN_HEADER, TOKEN))
                .andReturn()
                .getResponse()
                .getStatus();
        assertThat(withoutCredentials).isIn(400, 401, 403);
        assertThat(tokenWithoutInstance).isIn(400, 401, 403);
    }

    private MvcResult version(String token, String traceId) throws Exception {
        var request = get("/agent/version")
                .header(AgentAccessFilter.INSTANCE_HEADER, INSTANCE)
                .header("X-Trace-Id", traceId);
        if (token != null) {
            request.header(AgentAccessFilter.TOKEN_HEADER, token);
        }
        return mockMvc.perform(request).andReturn();
    }
}
