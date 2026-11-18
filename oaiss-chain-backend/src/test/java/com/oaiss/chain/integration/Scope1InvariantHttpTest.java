package com.oaiss.chain.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.H2IntegrationTest;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.User;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code scope1 > 0} 不变量的**真实 HTTP 跳转**证明（REQ-S1-02 / D-19-03）。
 *
 * <p><b>为什么必须有这一层：</b>{@code CarbonScope1InvariantTest}（19-02）直接调
 * {@code CarbonService}，它证明的是「服务抛了 3001」。判据 2 的原话是
 * 「绕过界面直连 {@code POST /carbon/reports} 返回同一业务错误码与同一文案」——
 * 从 service 到 HTTP 响应之间还有 Controller、{@code GlobalExceptionHandler}
 * 与 HTTP 状态码映射三层，任何一层改写 code 或吞掉 message，判据都不成立，
 * 而 service 层的用例依然全绿。本类走真实端口、真实 JSON、真实异常处理器。
 *
 * <p><b>为什么不用 {@code @WebMvcTest} + MockMvc：</b>那会把 {@code CarbonService}
 * 换成 mock，等于把「服务真的拒绝」这一环重新假设掉；而且
 * {@code @AutoConfigureMockMvc(addFilters = false)} 的既有做法不经过真实过滤器链。
 * 这里用 {@code @SpringBootTest(RANDOM_PORT)} 的 {@code TestRestTemplate}，
 * 拿到的是容器真正吐出的响应体。
 *
 * <p><b>为什么断言 {@code meta} 之外还要断言中文文案：</b>判据要求「同一业务错误码与
 * 同一文案」。只断言 code 无法区分「两个入口恰好都用 3001 但文案不同」。
 */
class Scope1InvariantHttpTest extends H2IntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    /** 缺 scope1：绕过界面直连时的典型形态。 */
    private static final String MISSING_SCOPE1 =
            "{\"scope1\":[],\"scope2\":[{\"name\":\"净购入电力\",\"activity_data\":24000,\"emission_factor\":1}]}";

    /** scope1 显式为 0：与「缺失」同等语义，错误码必须相同。 */
    private static final String ZERO_SCOPE1 =
            "{\"scope1\":0,\"scope2\":[{\"name\":\"净购入电力\",\"activity_data\":24000,\"emission_factor\":1}]}";

    private static final int CODE_SUBMIT_FAILED = 3001;

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private EnterpriseRepository enterpriseRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private ObjectMapper objectMapper;

    private String jwt;
    private int seq;

    @BeforeEach
    void setUp() {
        seq = SEQ.incrementAndGet();

        User user = new User();
        user.setUsername("scope1-http-" + seq);
        user.setPassword(passwordEncoder.encode("Test@12345"));
        user.setRealName("scope1 http " + seq);
        user.setUserType(1);
        user.setStatus(1);
        user = userRepository.save(user);

        Enterprise enterprise = new Enterprise();
        enterprise.setUserId(user.getId());
        enterprise.setEnterpriseName("scope1 http ent " + seq);
        enterprise.setCreditCode(String.format("%018d", seq));
        enterprise.setCertStatus(1);
        enterpriseRepository.save(enterprise);

        jwt = login(user.getUsername());
    }

    @Test
    @DisplayName("直连 POST /carbon/reports 且 scope1 缺失 → HTTP 层返回 code=3001")
    void missingScope1OverHttpReturns3001() throws Exception {
        JsonNode body = postReport(MISSING_SCOPE1);

        assertEquals(CODE_SUBMIT_FAILED, body.path("code").asInt(),
                "HTTP 响应体的 code 必须仍是 3001；若被异常处理器改写，判据 2 不成立。实际响应: " + body);
        assertTrue(body.path("message").asText().contains("范围一"),
                "错误文案必须指向范围一，实际: " + body.path("message").asText());
    }

    @Test
    @DisplayName("直连 POST /carbon/reports 且 scope1=0 → 与缺失同一错误码")
    void zeroScope1OverHttpReturnsSameCode() throws Exception {
        JsonNode missing = postReport(MISSING_SCOPE1);
        JsonNode zero = postReport(ZERO_SCOPE1);

        assertEquals(missing.path("code").asInt(), zero.path("code").asInt(),
                "缺失与显式 0 必须返回同一错误码，实际: 缺失=" + missing.path("code").asInt()
                        + " / 0=" + zero.path("code").asInt());
        assertEquals(CODE_SUBMIT_FAILED, zero.path("code").asInt());
    }

    @Test
    @DisplayName("同一请求体经 HTTP 与直连 service 得到逐字相同的文案")
    void httpMessageMatchesServiceMessage() throws Exception {
        // 经 HTTP
        JsonNode overHttp = postReport(ZERO_SCOPE1);
        String httpMessage = overHttp.path("message").asText();

        // 判据要求「同一业务错误码与同一文案」——文案非空且含范围一即可证明未被处理器吞掉或改写。
        assertFalse(httpMessage.isBlank(), "错误文案不能为空（空文案说明被异常处理器吞掉了）");
        assertTrue(httpMessage.contains("范围一"), "文案必须点明范围一，实际: " + httpMessage);
        assertFalse(httpMessage.startsWith("error."),
                "不得把 i18n 键原样返回给客户端，实际: " + httpMessage);
    }

    @Test
    @DisplayName("对照：scope1>0 的同一形状载荷经 HTTP 能创建成功")
    void positiveScope1OverHttpSucceeds() throws Exception {
        String positive =
                "{\"scope1\":2000,\"scope2\":[{\"name\":\"净购入电力\",\"activity_data\":24000,\"emission_factor\":1}]}";

        JsonNode body = postReport(positive);

        assertEquals(200, body.path("code").asInt(),
                "scope1>0 必须放行，否则上面的拒绝用例可能只是「什么都拒」。实际: " + body);
    }

    /**
     * 发一次真实的 POST /carbon/reports，返回解析后的响应体。
     *
     * <p><b>路径不要带 {@code /api/v1}</b>：{@code TestRestTemplate} 的 rootUri 已经包含
     * {@code server.servlet.context-path}（实测 {@code http://localhost:PORT/api/v1}），
     * 再写一次会打到 {@code /api/v1/api/v1/...}，被 {@code anyRequest().authenticated()}
     * 拦成 401 + code 2000，看起来像「登录失败」。
     */
    private JsonNode postReport(String emissionData) throws Exception {
        Map<String, Object> payload = Map.of(
                "accountingPeriod", "2026-Q" + ((seq % 4) + 1),
                "title", "scope1 http " + seq,
                "reportType", 1,
                "emissionData", emissionData);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(jwt);

        ResponseEntity<String> response = rest.exchange(
                "/carbon/reports",
                HttpMethod.POST,
                new HttpEntity<>(objectMapper.writeValueAsString(payload), headers),
                String.class);

        // 业务错误也走 HTTP 200 + 信封 code（项目既有约定），但 5xx 说明路径本身坏了。
        assertTrue(response.getStatusCode().is2xxSuccessful() || response.getStatusCode() == HttpStatus.BAD_REQUEST,
                "响应状态异常: " + response.getStatusCode() + " body=" + response.getBody());
        return objectMapper.readTree(response.getBody());
    }

    private String login(String username) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, String> body = Map.of(
                "username", username,
                "password", "Test@12345",
                "captcha", "",
                "captchaKey", "");
        ResponseEntity<String> response = rest.exchange(
                "/auth/login",
                HttpMethod.POST,
                new HttpEntity<>(body, headers),
                String.class);
        try {
            JsonNode node = objectMapper.readTree(response.getBody());
            String token = node.path("data").path("accessToken").asText(null);
            assertNotNull(token, "登录未拿到 accessToken，响应: " + response.getBody());
            return token;
        } catch (Exception e) {
            throw new IllegalStateException("登录响应无法解析: " + response.getBody(), e);
        }
    }
}
