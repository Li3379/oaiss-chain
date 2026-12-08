package com.oaiss.chain.exception;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.constant.ErrorMessage;
import com.oaiss.chain.dto.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 全局异常处理器测试
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class GlobalExceptionHandlerTest {

    private GlobalExceptionHandler handler;
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        handler = new GlobalExceptionHandler();
        request = mock(HttpServletRequest.class);
        when(request.getRequestURI()).thenReturn("/api/v1/test");
    }

    // ==================== Business Exceptions ====================

    @Test
    @DisplayName("处理业务异常 - 认证授权错误码返回401")
    void handleBusinessException_AuthCode_Returns401() {
        BusinessException ex = new BusinessException(ErrorCode.LOGIN_FAILED, "登录失败");
        ResponseEntity<ApiResponse<Void>> response = handler.handleBusinessException(ex, request);
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertEquals(ErrorCode.LOGIN_FAILED, response.getBody().getCode());
    }

    @Test
    @DisplayName("处理业务异常 - 权限拒绝错误码返回403")
    void handleBusinessException_PermissionDenied_Returns403() {
        BusinessException ex = new BusinessException(ErrorCode.PERMISSION_DENIED, "无权限");
        ResponseEntity<ApiResponse<Void>> response = handler.handleBusinessException(ex, request);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    }

    @Test
    @DisplayName("处理业务异常 - 无准入证书返回403而非400")
    void handleBusinessException_AdmissionRequired_Returns403() {
        BusinessException ex = new BusinessException(ErrorCode.ADMISSION_REQUIRED, "无有效准入证书");
        ResponseEntity<ApiResponse<Void>> response = handler.handleBusinessException(ex, request);
        // 证书缺失是「你没有资格做这件事」，不是「你的请求参数写错了」。
        // 返回 400 会让调用方误判成参数问题而无谓重试。
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals(ErrorCode.ADMISSION_REQUIRED, response.getBody().getCode());
    }

    @Test
    @DisplayName("处理业务异常 - 无审核资格证返回403而非400")
    void handleBusinessException_QualificationRequired_Returns403() {
        BusinessException ex = new BusinessException(ErrorCode.QUALIFICATION_REQUIRED, "无有效资格证");
        ResponseEntity<ApiResponse<Void>> response = handler.handleBusinessException(ex, request);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals(ErrorCode.QUALIFICATION_REQUIRED, response.getBody().getCode());
    }

    @Test
    @DisplayName("处理业务异常 - 资源不存在错误码返回404")
    void handleBusinessException_ResourceNotFound_Returns404() {
        BusinessException ex = new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "不存在");
        ResponseEntity<ApiResponse<Void>> response = handler.handleBusinessException(ex, request);
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    @Test
    @DisplayName("处理业务异常 - 公共错误码返回400")
    void handleBusinessException_CommonCode_Returns400() {
        BusinessException ex = new BusinessException(ErrorCode.PARAM_ERROR, "参数错误");
        ResponseEntity<ApiResponse<Void>> response = handler.handleBusinessException(ex, request);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    }

    @Test
    @DisplayName("处理业务异常 - 未知错误码返回400")
    void handleBusinessException_UnknownCode_Returns400() {
        BusinessException ex = new BusinessException(9999, "未知");
        ResponseEntity<ApiResponse<Void>> response = handler.handleBusinessException(ex, request);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    }

    @Test
    @DisplayName("处理认证异常 - 返回401")
    void handleAuthenticationException_Returns401() {
        AuthenticationException ex = new AuthenticationException(ErrorCode.TOKEN_INVALID, "Token无效");
        // 认证异常信封的 data 是 Object（锁定态要放 retryAfterMinutes），故此处类型随之放宽
        ResponseEntity<ApiResponse<Object>> response = handler.handleAuthenticationException(ex, request);
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
    }

    @Test
    @DisplayName("处理授权异常 - 返回403")
    void handleAuthorizationException_Returns403() {
        AuthorizationException ex = AuthorizationException.permissionDenied();
        ResponseEntity<ApiResponse<Void>> response = handler.handleAuthorizationException(ex, request);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    }

    // ==================== Validation Exceptions ====================

    @Test
    @DisplayName("处理@Valid校验失败异常")
    void handleMethodArgumentNotValidException_Returns400() {
        MethodArgumentNotValidException ex = mock(MethodArgumentNotValidException.class);
        BindingResult bindingResult = mock(BindingResult.class);
        when(ex.getBindingResult()).thenReturn(bindingResult);
        when(bindingResult.getFieldErrors()).thenReturn(List.of(new FieldError("obj", "name", "不能为空")));

        ResponseEntity<?> response = handler.handleMethodArgumentNotValidException(ex, request);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    }

    @Test
    @DisplayName("处理@Validated校验失败异常")
    void handleConstraintViolationException_Returns400() {
        @SuppressWarnings("unchecked")
        ConstraintViolation<String> violation = mock(ConstraintViolation.class);
        when(violation.getMessage()).thenReturn("不能为空");
        ConstraintViolationException ex = new ConstraintViolationException(Set.of(violation));

        ResponseEntity<?> response = handler.handleConstraintViolationException(ex, request);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    }

    @Test
    @DisplayName("处理缺少请求参数异常")
    void handleMissingServletRequestParameterException_Returns400() {
        MissingServletRequestParameterException ex = new MissingServletRequestParameterException("id", "Long");
        ResponseEntity<ApiResponse<Void>> response = handler.handleMissingServletRequestParameterException(ex, request);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertTrue(response.getBody().getMessage().contains("id"));
    }

    @Test
    @DisplayName("处理参数类型不匹配异常")
    void handleMethodArgumentTypeMismatchException_Returns400() {
        MethodArgumentTypeMismatchException ex = new MethodArgumentTypeMismatchException("abc", Long.class, "id", null, null);
        ResponseEntity<ApiResponse<Void>> response = handler.handleMethodArgumentTypeMismatchException(ex, request);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    }

    @Test
    @DisplayName("处理请求体解析异常")
    void handleHttpMessageNotReadableException_Returns400() {
        HttpMessageNotReadableException ex = new HttpMessageNotReadableException("解析失败", (org.springframework.http.HttpInputMessage) null);
        ResponseEntity<ApiResponse<Void>> response = handler.handleHttpMessageNotReadableException(ex, request);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    }

    // ==================== HTTP Exceptions ====================

    @Test
    @DisplayName("处理请求方法不支持异常")
    void handleHttpRequestMethodNotSupportedException_Returns405() {
        HttpRequestMethodNotSupportedException ex = new HttpRequestMethodNotSupportedException("DELETE");
        ResponseEntity<ApiResponse<Void>> response = handler.handleHttpRequestMethodNotSupportedException(ex, request);
        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, response.getStatusCode());
    }

    @Test
    @DisplayName("处理404异常")
    void handleNoHandlerFoundException_Returns404() {
        NoHandlerFoundException ex = new NoHandlerFoundException("GET", "/api/v1/missing", null);
        ResponseEntity<ApiResponse<Void>> response = handler.handleNoHandlerFoundException(ex, request);
        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    }

    @Test
    @DisplayName("处理文件上传大小超限异常")
    void handleMaxUploadSizeExceededException_Returns400() {
        MaxUploadSizeExceededException ex = new MaxUploadSizeExceededException(104857600);
        ResponseEntity<ApiResponse<Void>> response = handler.handleMaxUploadSizeExceededException(ex, request);
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    }

    // ==================== Spring Security Exceptions ====================

    @Test
    @DisplayName("处理BadCredentialsException - 返回401")
    void handleBadCredentialsException_Returns401() {
        BadCredentialsException ex = new BadCredentialsException("密码错误");
        ResponseEntity<ApiResponse<Void>> response = handler.handleBadCredentialsException(ex, request);
        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
    }

    @Test
    @DisplayName("处理AccessDeniedException - 返回403")
    void handleAccessDeniedException_Returns403() {
        AccessDeniedException ex = new AccessDeniedException("拒绝访问");
        ResponseEntity<ApiResponse<Void>> response = handler.handleAccessDeniedException(ex, request);
        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    }

    @Test
    @DisplayName("处理认证异常 - 2001 未锁定态把 remainingAttempts 放进 data（键集只有它）")
    void handleAuthenticationException_LoginFailedCarriesRemainingAttempts() {
        AuthenticationException ex = AuthenticationException.loginFailed(4);

        ResponseEntity<ApiResponse<Object>> response = handler.handleAuthenticationException(ex, request);

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertEquals(ErrorCode.LOGIN_FAILED, response.getBody().getCode());
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> data = (java.util.Map<String, Object>) response.getBody().getData();
        assertEquals(java.util.Set.of("remainingAttempts"), data.keySet());
        assertEquals(4, data.get("remainingAttempts"));
    }

    @Test
    @DisplayName("处理认证异常 - 2018 锁定态只回带 retryAfterMinutes，不回带剩余次数/失败次数")
    void handleAuthenticationException_LoginLockedDoesNotLeakAttemptCounters() {
        AuthenticationException ex = AuthenticationException.loginLocked(7);

        ResponseEntity<ApiResponse<Object>> response = handler.handleAuthenticationException(ex, request);

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, response.getStatusCode());
        assertEquals(ErrorCode.LOGIN_LOCKED, response.getBody().getCode());
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> data = (java.util.Map<String, Object>) response.getBody().getData();
        assertEquals(java.util.Set.of("retryAfterMinutes"), data.keySet());
        assertEquals(7, data.get("retryAfterMinutes"));
    }

    @Test
    @DisplayName("处理认证异常 - 2019 会话吊销：401、data 为 null、正文不写吊销原因")
    void handleAuthenticationException_SessionRevokedStaysGeneric() {
        AuthenticationException ex = AuthenticationException.sessionRevoked();

        ResponseEntity<ApiResponse<Object>> response = handler.handleAuthenticationException(ex, request);

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertEquals(ErrorCode.SESSION_REVOKED, response.getBody().getCode());
        assertNull(response.getBody().getData(), "2019 不得回带任何结构化数据");

        String message = response.getBody().getMessage();
        assertNotNull(message);
        // 单测里 messageSource 为 null，取到的是键名；解析后是「登录状态已失效，请重新登录」。
        // 两种形态都不得携带具体吊销原因。
        assertFalse(message.contains("登出"), message);
        assertFalse(message.contains("改密"), message);
        assertFalse(message.contains("管理员"), message);
    }

    // ==================== ResponseStatusException（上游 AI/ML 失败） ====================

    /**
     * E1 回归：CopilotController.forward 把 ML 的 401/不可达翻成 502 后抛出
     * ResponseStatusException。处理器若没有这个分支，异常会落进兜底 500 + code 1000，
     * 前端拿到的文案与「数据库炸了」完全相同，用户以为整页系统故障，
     * 而实际只是一条非阻塞的 AI 建议没取到。PRO §8.3 的 6000 码此前全仓从未被抛出。
     */
    @Test
    @DisplayName("处理 ResponseStatusException(502) - 归为 6000 ML_SERVICE_UNAVAILABLE，而不是兜底 500/1000")
    void handleResponseStatusException_BadGateway_MapsToMlServiceUnavailable() {
        ResponseStatusException ex = new ResponseStatusException(
                HttpStatus.BAD_GATEWAY, "AI 智囊服务鉴权配置异常，请联系管理员检查 ML_SERVICE_SECRET");

        ResponseEntity<ApiResponse<Void>> response = handler.handleResponseStatusException(ex, request);

        // HTTP 语义保持 502（上游网关失败），业务码必须能被前端识别为「AI 暂不可用」
        assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
        assertEquals(ErrorCode.ML_SERVICE_UNAVAILABLE, response.getBody().getCode());
        assertNotEquals(ErrorCode.SYSTEM_ERROR, response.getBody().getCode());
        // 上游原因只进日志：ML_SERVICE_SECRET 这类部署细节不得回给终端用户
        assertFalse(String.valueOf(response.getBody().getMessage()).contains("ML_SERVICE_SECRET"));
    }

    @Test
    @DisplayName("处理 ResponseStatusException(503/504) - 同为 6000，不落兜底 1000")
    void handleResponseStatusException_OtherGatewayErrors_AlsoMapTo6000() {
        for (HttpStatus status : new HttpStatus[]{HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.GATEWAY_TIMEOUT}) {
            ResponseEntity<ApiResponse<Void>> response = handler.handleResponseStatusException(
                    new ResponseStatusException(status, "upstream down"), request);

            assertEquals(status, response.getStatusCode());
            assertEquals(ErrorCode.ML_SERVICE_UNAVAILABLE, response.getBody().getCode(), status.name());
        }
    }

    @Test
    @DisplayName("处理 ResponseStatusException(4xx) - 保留声明状态码，不套 6000 也不退回 500")
    void handleResponseStatusException_ClientError_KeepsDeclaredStatus() {
        // 把「调用方请求有误」套成 6000 会说成「AI 挂了」；退回 500 会说成「系统故障」。
        // 两者都会让用户/运维找错方向，所以保留异常自己声明的 4xx。
        ResponseEntity<ApiResponse<Void>> response = handler.handleResponseStatusException(
                new ResponseStatusException(HttpStatus.NOT_FOUND, "no such upstream path"), request);

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertNotEquals(ErrorCode.ML_SERVICE_UNAVAILABLE, response.getBody().getCode());
        assertNotEquals(ErrorCode.SYSTEM_ERROR, response.getBody().getCode());
    }

    // ==================== Unknown Exception ====================

    @Test
    @DisplayName("处理未知异常 - 返回500")
    void handleException_Returns500() {
        Exception ex = new RuntimeException("未知错误");
        ResponseEntity<ApiResponse<Void>> response = handler.handleException(ex, request);
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        assertEquals(ErrorCode.SYSTEM_ERROR, response.getBody().getCode());
    }
}
