package com.oaiss.chain.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.constant.ErrorMessage;
import com.oaiss.chain.dto.ApiResponse;
import com.oaiss.chain.util.MessageUtils;

import java.io.IOException;

/**
 * JWT认证入口点
 * 处理未认证的请求（返回401）
 *
 * <p><b>分级出码：</b>未认证的原因由 {@link JwtAuthenticationFilter} 写入请求属性
 * {@link JwtAuthenticationFilter#AUTH_FAILURE_ATTRIBUTE}，本类据此返回 2019/2003/2002；
 * 无法判定原因时（无令牌、路径本身被拒）仍返回 2000 与原固定文案，保持向后兼容。</p>
 *
 * @author OAISS Team
 */
@Slf4j
@Component
public class JwtAuthenticationEntryPoint implements AuthenticationEntryPoint {

    private final ObjectMapper objectMapper;

    public JwtAuthenticationEntryPoint(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void commence(
            HttpServletRequest request,
            HttpServletResponse response,
            AuthenticationException authException) throws IOException {

        log.warn("Unauthorized request: {} - {}", request.getRequestURI(), authException.getMessage());

        response.setContentType("application/json;charset=UTF-8");
        // 三种细分原因都是「认证失败」，HTTP 语义统一为 401；只有账号锁定用 429
        // （锁定在 GlobalExceptionHandler 里产出，不经过本入口点）。
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);

        ApiResponse<Void> apiResponse = resolvePayload(request);

        response.getWriter().write(objectMapper.writeValueAsString(apiResponse));
    }

    /**
     * 按过滤器留下的失败原因选择错误码与文案。
     *
     * <p><b>文案里不含 username / userId / 失败次数</b>：2003/2019 的消息对所有主体完全相同，
     * 避免响应体成为「这个账号是否存在 / 是否在某处登录过」的侧信道。</p>
     */
    private ApiResponse<Void> resolvePayload(HttpServletRequest request) {
        Object failure = request.getAttribute(JwtAuthenticationFilter.AUTH_FAILURE_ATTRIBUTE);
        if (failure instanceof JwtAuthenticationFilter.AuthFailure reason) {
            return switch (reason) {
                case SESSION_REVOKED -> ApiResponse.error(
                        ErrorCode.SESSION_REVOKED,
                        MessageUtils.getMessage(ErrorMessage.SESSION_REVOKED));
                case TOKEN_EXPIRED -> ApiResponse.error(
                        ErrorCode.TOKEN_EXPIRED,
                        MessageUtils.getMessage(ErrorMessage.TOKEN_EXPIRED));
                case TOKEN_INVALID -> ApiResponse.error(
                        ErrorCode.TOKEN_INVALID,
                        MessageUtils.getMessage(ErrorMessage.TOKEN_INVALID));
            };
        }
        // 无属性：保持原有精确文案（JwtAuthenticationEntryPointTest 断言了它），
        // 不改成 MessageUtils 以免随 JVM 默认 locale 抖动。
        return ApiResponse.error(
                ErrorCode.USER_NOT_LOGIN,
                "用户未登录或Token已过期，请重新登录");
    }
}
