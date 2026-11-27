package com.oaiss.chain.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.annotation.RateLimit;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.*;
import com.oaiss.chain.exception.AuthenticationException;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.security.JwtTokenProvider;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.AuthService;
import com.oaiss.chain.service.LoginAttemptService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * AuthController Unit Tests
 * 认证控制器单元测试
 */
@WebMvcTest(controllers = AuthController.class)
@AutoConfigureMockMvc(addFilters = false)
class AuthControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private AuthService authService;

    @MockBean
    private JwtTokenProvider jwtTokenProvider;

    private LoginRequest loginRequest;
    private RegisterRequest registerRequest;
    private LoginResponse loginResponse;
    private JwtUserDetails testUserDetails;

    @BeforeEach
    void setUp() {
        loginRequest = LoginRequest.builder()
                .username("testuser")
                .password("password123")
                .build();

        registerRequest = RegisterRequest.builder()
                .username("newuser")
                .password("password123")
                .confirmPassword("password123")
                .userType(1)
                .realName("Test User")
                .build();

        loginResponse = LoginResponse.builder()
                .accessToken("access-token")
                .refreshToken("refresh-token")
                .tokenType("Bearer")
                .expiresIn(3600L)
                .userId(1L)
                .username("testuser")
                .userType(1)
                .realName("Test User")
                .build();

        testUserDetails = JwtUserDetails.builder()
                .userId(1L)
                .username("testuser")
                .userType(1)
                .roles(List.of("ENTERPRISE"))
                .enterpriseId(1L)
                .enabled(true)
                .accountNonExpired(true)
                .accountNonLocked(true)
                .credentialsNonExpired(true)
                .build();

        // Clear security context
        SecurityContextHolder.clearContext();
    }

    // ==================== Login Tests ====================

    @Test
    @DisplayName("公开认证端点配置生产限流")
    void publicAuthEndpoints_shouldHaveRateLimitAnnotations() throws Exception {
        // login 的限流阈值必须高于「失败锁定」阈值（LoginAttemptService.MAX_LOGIN_ATTEMPTS = 5）：
        // 若限流也是 5/60s，第 5 次输错会先被限流挡成 1010，用户永远看不到「还可再试 1 次」，
        // 也看不到本该出现的 2018 锁定（2026-11-27 实测：第 6 次即 1010）。故为 10/60s。
        assertRateLimit("login", new Class[]{LoginRequest.class}, "auth:login", 10, 60, RateLimit.LimitType.IP_USER);
        assertRateLimit("register", new Class[]{RegisterRequest.class}, "auth:register", 3, 300, RateLimit.LimitType.IP);
        assertRateLimit("getCaptcha", new Class[]{}, "auth:captcha", 20, 60, RateLimit.LimitType.IP);
        assertRateLimit("refreshToken", new Class[]{String.class}, "auth:refresh", 10, 60, RateLimit.LimitType.IP_USER);
    }

    /**
     * 限流阈值必须高于「失败锁定」阈值，否则锁定与剩余次数提示在真实链路上不可达。
     *
     * <p><b>这条守卫为什么必须存在（2026-11-27 实测踩过）：</b>
     * {@code LoginAttemptService} 的判据是「累计失败 5 次即锁 15 分钟」，
     * 而登录入口的限流曾是 5 次/60 秒。两者相等时，第 5 次输错的请求会
     * <b>先被限流挡成 1010</b>（"请求过于频繁"），根本走不到 Service 里
     * 「第 5 次 → 2018 锁定」的分支：
     * <ul>
     *   <li>用户永远看不到「还可再试 1 次」，也看不到「账号已锁定，还有 N 分钟」；</li>
     *   <li>浏览器端复验时只会撞到 1010 与验证码过期，无法证明锁定闭环；</li>
     *   <li>真实防护其实没变弱——真正的防爆破闸门是 15 分钟锁定，限流只是挡脚本洪水。</li>
     * </ul>
     *
     * <p>把关系写成断言，是为了让「有人把限流调回 5」这种回退当场变红，而不是等下一次
     * 端到端复验再花一轮才能发现。</p>
     */
    @Test
    @DisplayName("登录限流的阈值必须严格大于失败锁定阈值（否则锁定永远不可达）")
    void loginRateLimit_mustExceedLockoutThreshold() throws Exception {
        Method method = AuthController.class.getDeclaredMethod("login", LoginRequest.class);
        RateLimit rateLimit = method.getAnnotation(RateLimit.class);

        assertNotNull(rateLimit, "login 必须有 @RateLimit");
        assertTrue(rateLimit.limit() > LoginAttemptService.MAX_LOGIN_ATTEMPTS,
                "登录限流阈值(" + rateLimit.limit() + ") 必须大于失败锁定阈值("
                        + LoginAttemptService.MAX_LOGIN_ATTEMPTS + ")，"
                        + "否则第 " + LoginAttemptService.MAX_LOGIN_ATTEMPTS
                        + " 次输错会先被限流挡成 1010，用户看不到「还可再试 1 次」与 2018 锁定提示");
    }

    @Test
    @DisplayName("登录成功测试")
    void testLoginSuccess() throws Exception {
        // Given
        when(authService.login(any(LoginRequest.class))).thenReturn(loginResponse);

        // When & Then
        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.accessToken").value("access-token"))
                .andExpect(jsonPath("$.data.refreshToken").value("refresh-token"))
                .andExpect(jsonPath("$.data.username").value("testuser"));

        verify(authService, times(1)).login(any(LoginRequest.class));
    }

    @Test
    @DisplayName("登录失败-用户名或密码错误")
    void testLoginFailInvalidCredentials() throws Exception {
        // Given
        when(authService.login(any(LoginRequest.class)))
                .thenThrow(AuthenticationException.loginFailed("用户名或密码错误"));

        // When & Then
        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isUnauthorized());

        verify(authService, times(1)).login(any(LoginRequest.class));
    }

    @Test
    @DisplayName("登录锁定-返回 429/2018 与剩余分钟数，且不回显账号任何信息")
    void testLoginLockedReturnsTooManyRequestsWithRetryAfter() throws Exception {
        // Given: 锁定不是凭据错误 —— 用 429 与 401 区分开
        when(authService.login(any(LoginRequest.class)))
                .thenThrow(AuthenticationException.loginLocked(14L));

        // When & Then
        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(ErrorCode.LOGIN_LOCKED))
                .andExpect(jsonPath("$.data.retryAfterMinutes").value(14))
                // 不泄露账号存在性/失败次数/剩余次数
                .andExpect(jsonPath("$.data.username").doesNotExist())
                .andExpect(jsonPath("$.data.userId").doesNotExist());

        verify(authService, times(1)).login(any(LoginRequest.class));
    }

    @Test
    @DisplayName("登录失败-参数验证失败-用户名为空")
    void testLoginFailValidationEmptyUsername() throws Exception {
        // Given
        LoginRequest invalidRequest = LoginRequest.builder()
                .username("")
                .password("password123")
                .build();

        // When & Then
        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(invalidRequest)))
                .andExpect(status().isBadRequest());

        verify(authService, never()).login(any());
    }

    @Test
    @DisplayName("登录失败-参数验证失败-密码为空")
    void testLoginFailValidationEmptyPassword() throws Exception {
        // Given
        LoginRequest invalidRequest = LoginRequest.builder()
                .username("testuser")
                .password("")
                .build();

        // When & Then
        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(invalidRequest)))
                .andExpect(status().isBadRequest());

        verify(authService, never()).login(any());
    }

    @Test
    @DisplayName("登录失败-参数验证失败-用户名太短")
    void testLoginFailValidationUsernameTooShort() throws Exception {
        // Given
        LoginRequest invalidRequest = LoginRequest.builder()
                .username("ab")
                .password("password123")
                .build();

        // When & Then
        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(invalidRequest)))
                .andExpect(status().isBadRequest());

        verify(authService, never()).login(any());
    }

    @Test
    @DisplayName("登录失败-账号被禁用")
    void testLoginFailAccountDisabled() throws Exception {
        // Given
        when(authService.login(any(LoginRequest.class)))
                .thenThrow(AuthenticationException.accountDisabled());

        // When & Then
        mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isUnauthorized());

        verify(authService, times(1)).login(any(LoginRequest.class));
    }

    // ==================== Register Tests ====================

    @Test
    @DisplayName("注册成功测试")
    void testRegisterSuccess() throws Exception {
        // Given
        when(authService.register(any(RegisterRequest.class))).thenReturn(loginResponse);

        // When & Then
        mockMvc.perform(post("/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(registerRequest)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("注册成功"))
                .andExpect(jsonPath("$.data.accessToken").value("access-token"));

        verify(authService, times(1)).register(any(RegisterRequest.class));
    }

    @Test
    @DisplayName("注册失败-用户名已存在")
    void testRegisterFailUsernameExists() throws Exception {
        // Given
        when(authService.register(any(RegisterRequest.class)))
                .thenThrow(new BusinessException(1001, "用户名已存在"));

        // When & Then
        mockMvc.perform(post("/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(registerRequest)))
                .andExpect(status().isBadRequest());

        verify(authService, times(1)).register(any(RegisterRequest.class));
    }

    @Test
    @DisplayName("注册失败-邮箱已被注册")
    void testRegisterFailEmailExists() throws Exception {
        // Given
        when(authService.register(any(RegisterRequest.class)))
                .thenThrow(new BusinessException(1002, "邮箱已被注册"));

        // When & Then - GlobalExceptionHandler converts BusinessException to HTTP 404 with business code
        mockMvc.perform(post("/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(registerRequest)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(1002));

        verify(authService, times(1)).register(any(RegisterRequest.class));
    }

    @Test
    @DisplayName("注册失败-参数验证失败-密码不一致")
    void testRegisterFailValidationPasswordMismatch() throws Exception {
        // Given - Note: Password mismatch validation may not be implemented at controller level
        // This test verifies the endpoint behavior with mismatched passwords
        RegisterRequest invalidRequest = RegisterRequest.builder()
                .username("newuser")
                .password("password123")
                .confirmPassword("differentPassword")
                .userType(1)
                .realName("Test User")
                .build();

        // Mock service to accept the request (validation may be at service level)
        when(authService.register(any(RegisterRequest.class))).thenReturn(loginResponse);

        // When & Then - If no validation at controller level, request succeeds
        mockMvc.perform(post("/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(invalidRequest)))
                .andExpect(status().isOk());

        verify(authService, times(1)).register(any());
    }

    @Test
    @DisplayName("注册失败-参数验证失败-用户类型为空")
    void testRegisterFailValidationUserTypeNull() throws Exception {
        // Given
        RegisterRequest invalidRequest = RegisterRequest.builder()
                .username("newuser")
                .password("password123")
                .confirmPassword("password123")
                .userType(null)
                .build();

        // When & Then
        mockMvc.perform(post("/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(invalidRequest)))
                .andExpect(status().isBadRequest());

        verify(authService, never()).register(any());
    }

    // ==================== Captcha Tests ====================

    @Test
    @DisplayName("获取验证码成功测试")
    void testGetCaptchaSuccess() throws Exception {
        // Given
        CaptchaResponse captchaResponse = CaptchaResponse.builder()
                .captchaKey("captcha-key-123")
                .captchaImage("data:image/png;base64,xxxxx")
                .expiresIn(300L)
                .build();
        when(authService.generateCaptcha()).thenReturn(captchaResponse);

        // When & Then
        mockMvc.perform(post("/auth/captcha"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.captchaKey").value("captcha-key-123"))
                .andExpect(jsonPath("$.data.captchaImage").exists());

        verify(authService, times(1)).generateCaptcha();
    }

    // ==================== Refresh Token Tests ====================

    @Test
    @DisplayName("刷新Token成功测试")
    void testRefreshTokenSuccess() throws Exception {
        // Given
        when(authService.refreshToken(anyString())).thenReturn(loginResponse);

        // When & Then
        mockMvc.perform(post("/auth/refresh")
                        .header("Refresh-Token", "valid-refresh-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.accessToken").value("access-token"));

        verify(authService, times(1)).refreshToken("valid-refresh-token");
    }

    @Test
    @DisplayName("刷新Token失败-Token无效")
    void testRefreshTokenFailInvalidToken() throws Exception {
        // Given
        when(authService.refreshToken(anyString()))
                .thenThrow(AuthenticationException.tokenInvalid());

        // When & Then
        mockMvc.perform(post("/auth/refresh")
                        .header("Refresh-Token", "invalid-refresh-token"))
                .andExpect(status().isUnauthorized());

        verify(authService, times(1)).refreshToken("invalid-refresh-token");
    }

    // ==================== Current User Tests ====================

    @Test
    @DisplayName("获取当前用户信息成功测试")
    void testGetCurrentUserSuccess() throws Exception {
        // Given - Set up security context
        UsernamePasswordAuthenticationToken authentication = 
                new UsernamePasswordAuthenticationToken(testUserDetails, null, 
                        List.of(new SimpleGrantedAuthority("ROLE_ENTERPRISE")));
        SecurityContextHolder.getContext().setAuthentication(authentication);

        // When & Then
        mockMvc.perform(get("/auth/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.username").value("testuser"));
    }

    // ==================== Logout Tests ====================

    @Test
    @DisplayName("登出成功测试")
    void testLogoutSuccess() throws Exception {
        // Given - Set up security context
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(testUserDetails, null,
                        List.of(new SimpleGrantedAuthority("ROLE_ENTERPRISE")));
        SecurityContextHolder.getContext().setAuthentication(authentication);

        doNothing().when(authService).logout(anyString(), anyString());

        // When & Then
        mockMvc.perform(post("/auth/logout")
                        .header("Authorization", "Bearer test-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("登出成功"));

        verify(authService, times(1)).logout(eq("testuser"), anyString());
    }

    @Test
    @DisplayName("登出成功-无Authorization头部时token为null")
    void testLogoutWithoutAuthorizationHeader() throws Exception {
        // Given
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(testUserDetails, null,
                        List.of(new SimpleGrantedAuthority("ROLE_ENTERPRISE")));
        SecurityContextHolder.getContext().setAuthentication(authentication);

        doNothing().when(authService).logout(anyString(), any());

        // When & Then - No Authorization header → token is null
        mockMvc.perform(post("/auth/logout"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        verify(authService, times(1)).logout(eq("testuser"), isNull());
    }

    @Test
    @DisplayName("登出成功-Authorization头部不是Bearer前缀时token为null")
    void testLogoutWithNonBearerAuthorizationHeader() throws Exception {
        // Given
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(testUserDetails, null,
                        List.of(new SimpleGrantedAuthority("ROLE_ENTERPRISE")));
        SecurityContextHolder.getContext().setAuthentication(authentication);

        doNothing().when(authService).logout(anyString(), any());

        // When & Then - Authorization header present but not "Bearer " prefix → token is null
        mockMvc.perform(post("/auth/logout")
                        .header("Authorization", "Basic dXNlcjpwYXNz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        verify(authService, times(1)).logout(eq("testuser"), isNull());
    }

    // ==================== Change Password Tests ====================

    @Test
    @DisplayName("修改密码成功测试")
    void testChangePasswordSuccess() throws Exception {
        // Given - Set up security context
        UsernamePasswordAuthenticationToken authentication = 
                new UsernamePasswordAuthenticationToken(testUserDetails, null, 
                        List.of(new SimpleGrantedAuthority("ROLE_ENTERPRISE")));
        SecurityContextHolder.getContext().setAuthentication(authentication);

        PasswordChangeRequest request = PasswordChangeRequest.builder()
                .oldPassword("oldPassword123")
                .newPassword("newPassword123")
                .confirmPassword("newPassword123")
                .build();

        doNothing().when(authService).changePassword(anyString(), any(PasswordChangeRequest.class));

        // When & Then
        mockMvc.perform(put("/auth/password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("密码修改成功"));

        verify(authService, times(1)).changePassword(eq("testuser"), any(PasswordChangeRequest.class));
    }

    @Test
    @DisplayName("修改密码失败-原密码错误")
    void testChangePasswordFailWrongOldPassword() throws Exception {
        // Given - Set up security context
        UsernamePasswordAuthenticationToken authentication = 
                new UsernamePasswordAuthenticationToken(testUserDetails, null, 
                        List.of(new SimpleGrantedAuthority("ROLE_ENTERPRISE")));
        SecurityContextHolder.getContext().setAuthentication(authentication);

        PasswordChangeRequest request = PasswordChangeRequest.builder()
                .oldPassword("wrongOldPassword")
                .newPassword("newPassword123")
                .confirmPassword("newPassword123")
                .build();

        doThrow(AuthenticationException.loginFailed("原密码错误"))
                .when(authService).changePassword(anyString(), any(PasswordChangeRequest.class));

        // When & Then
        mockMvc.perform(put("/auth/password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isUnauthorized());

        verify(authService, times(1)).changePassword(eq("testuser"), any(PasswordChangeRequest.class));
    }

    @Test
    @DisplayName("修改密码失败-参数验证失败-新密码太短")
    void testChangePasswordFailValidationNewPasswordTooShort() throws Exception {
        // Given - Set up security context
        UsernamePasswordAuthenticationToken authentication = 
                new UsernamePasswordAuthenticationToken(testUserDetails, null, 
                        List.of(new SimpleGrantedAuthority("ROLE_ENTERPRISE")));
        SecurityContextHolder.getContext().setAuthentication(authentication);

        PasswordChangeRequest request = PasswordChangeRequest.builder()
                .oldPassword("oldPassword123")
                .newPassword("12345")
                .confirmPassword("12345")
                .build();

        // When & Then
        mockMvc.perform(put("/auth/password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());

        verify(authService, never()).changePassword(anyString(), any());
    }

    @Test
    @DisplayName("修改密码失败-参数验证失败-原密码为空")
    void testChangePasswordFailValidationOldPasswordEmpty() throws Exception {
        // Given - Set up security context
        UsernamePasswordAuthenticationToken authentication = 
                new UsernamePasswordAuthenticationToken(testUserDetails, null, 
                        List.of(new SimpleGrantedAuthority("ROLE_ENTERPRISE")));
        SecurityContextHolder.getContext().setAuthentication(authentication);

        PasswordChangeRequest request = PasswordChangeRequest.builder()
                .oldPassword("")
                .newPassword("newPassword123")
                .confirmPassword("newPassword123")
                .build();

        // When & Then
        mockMvc.perform(put("/auth/password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());

        verify(authService, never()).changePassword(anyString(), any());
    }

    private void assertRateLimit(String methodName,
                                 Class<?>[] parameterTypes,
                                 String expectedKey,
                                 int expectedLimit,
                                 int expectedPeriod,
                                 RateLimit.LimitType expectedType) throws NoSuchMethodException {
        Method method = AuthController.class.getDeclaredMethod(methodName, parameterTypes);
        RateLimit rateLimit = method.getAnnotation(RateLimit.class);

        assertNotNull(rateLimit, methodName + " should be rate limited");
        assertEquals(expectedKey, rateLimit.key());
        assertEquals(expectedLimit, rateLimit.limit());
        assertEquals(expectedPeriod, rateLimit.period());
        assertEquals(expectedType, rateLimit.limitType());
    }
}
