package com.oaiss.chain.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.oaiss.chain.constant.ErrorCode;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.BadCredentialsException;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@DisplayName("JwtAuthenticationEntryPoint unit tests")
class JwtAuthenticationEntryPointTest {

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @Test
    @DisplayName("commence should return 401 JSON payload")
    void commence_shouldReturnUnauthorizedPayload() throws Exception {
        JwtAuthenticationEntryPoint entryPoint = new JwtAuthenticationEntryPoint(objectMapper);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRequestURI("/api/v1/protected");
        MockHttpServletResponse response = new MockHttpServletResponse();

        entryPoint.commence(request, response, new BadCredentialsException("expired"));

        assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.getStatus());
        assertEquals("application/json;charset=UTF-8", response.getContentType());

        Map<?, ?> body = objectMapper.readValue(response.getContentAsString(), Map.class);
        assertEquals(ErrorCode.USER_NOT_LOGIN, body.get("code"));
        assertEquals("用户未登录或Token已过期，请重新登录", body.get("message"));
    }

    // ==================== 失败原因分级（属性由 JwtAuthenticationFilter 写入） ====================
    //
    // 只断言 code 与「不含账号信息」：message 走 MessageUtils，
    // 若断言精确文案会随 JVM 默认 locale 抖动（本测试没装 MessageSource）。

    @Test
    @DisplayName("属性=SESSION_REVOKED 时返回 401/2019，且响应体不含账号信息")
    void commence_sessionRevoked_shouldReturn2019() throws Exception {
        Map<?, ?> body = commenceWithFailure(JwtAuthenticationFilter.AuthFailure.SESSION_REVOKED);

        assertEquals(ErrorCode.SESSION_REVOKED, body.get("code"));
        assertNoAccountLeak(body, "enterprise001");
    }

    @Test
    @DisplayName("属性=TOKEN_EXPIRED 时返回 401/2003")
    void commence_tokenExpired_shouldReturn2003() throws Exception {
        Map<?, ?> body = commenceWithFailure(JwtAuthenticationFilter.AuthFailure.TOKEN_EXPIRED);

        assertEquals(ErrorCode.TOKEN_EXPIRED, body.get("code"));
        assertNoAccountLeak(body, "enterprise001");
    }

    @Test
    @DisplayName("属性=TOKEN_INVALID 时返回 401/2002")
    void commence_tokenInvalid_shouldReturn2002() throws Exception {
        Map<?, ?> body = commenceWithFailure(JwtAuthenticationFilter.AuthFailure.TOKEN_INVALID);

        assertEquals(ErrorCode.TOKEN_INVALID, body.get("code"));
        assertNoAccountLeak(body, "enterprise001");
    }

    private Map<?, ?> commenceWithFailure(JwtAuthenticationFilter.AuthFailure failure) throws Exception {
        JwtAuthenticationEntryPoint entryPoint = new JwtAuthenticationEntryPoint(objectMapper);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRequestURI("/api/v1/protected");
        request.setAttribute(JwtAuthenticationFilter.AUTH_FAILURE_ATTRIBUTE, failure);
        MockHttpServletResponse response = new MockHttpServletResponse();

        entryPoint.commence(request, response, new BadCredentialsException("denied"));

        assertEquals(HttpServletResponse.SC_UNAUTHORIZED, response.getStatus());
        return objectMapper.readValue(response.getContentAsString(), Map.class);
    }

    private static void assertNoAccountLeak(Map<?, ?> body, String username) {
        String raw = String.valueOf(body);
        assertFalse(raw.contains(username), "响应体不得回显用户名: " + raw);
        assertFalse(body.containsKey("username"), "响应体不得包含 username 字段: " + raw);
        assertFalse(body.containsKey("userId"), "响应体不得包含 userId 字段: " + raw);
        assertEquals(null, body.get("data"), "认证失败响应不携带 data（不泄露失败次数/剩余次数）");
    }
}
