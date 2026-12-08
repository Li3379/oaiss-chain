package com.oaiss.chain.exception;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.constant.ErrorMessage;
import com.oaiss.chain.dto.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 全局异常处理器
 * Global Exception Handler
 * 
 * 统一处理所有异常，返回标准格式的错误响应
 * 
 * @author OAISS Team
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    // ==================== 业务异常处理 ====================

    /**
     * 处理业务异常
     */
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Void>> handleBusinessException(
            BusinessException ex, HttpServletRequest request) {
        log.warn("业务异常: {} - {} - {}", request.getRequestURI(), ex.getCode(), ex.getMessage());
        
        return ResponseEntity
                .status(getHttpStatus(ex.getCode()))
                .body(ApiResponse.error(ex.getCode(), resolveMessage(ex.getMessage())));
    }

    /**
     * 处理认证异常
     *
     * <p><b>为什么返回类型是 {@code ApiResponse<Object>} 而不是 {@code ApiResponse<Void>}：</b>
     * 账号锁定要把剩余分钟数作为结构化字段放进 {@code data.retryAfterMinutes}，
     * 前端据此渲染常驻提示；其余分支的 {@code data} 仍为 null（信封 shape 不变）。</p>
     *
     * <p><b>为什么锁定用 429 而不是 401：</b>401 的语义是「你这份凭据不对」，客户端通常会
     * 清 token 并跳登录页；锁定只是「暂时不许再试」，凭据对不对还没被验证过。
     * 用 401 会让前端把刚刚输错的用户直接踢出会话流程，而且无法与真正的凭据错误区分。</p>
     */
    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ApiResponse<Object>> handleAuthenticationException(
            AuthenticationException ex, HttpServletRequest request) {
        log.warn("认证异常: {} - {}", request.getRequestURI(), ex.getMessage());

        // 锁定：429 + 剩余分钟数。锁定态只回带 retryAfterMinutes，不回带 username / 失败次数 /
        // 剩余次数 —— 对已锁定的账号再报计数，只会变成攻击者的进度条。
        if (Integer.valueOf(ErrorCode.LOGIN_LOCKED).equals(ex.getCode())) {
            Integer retryAfterMinutes = ex.getRetryAfterMinutes();
            ApiResponse<Object> body = retryAfterMinutes == null
                    ? ApiResponse.<Object>error(ex.getCode(), resolveMessage(ex.getMessage()))
                    : ApiResponse.<Object>error(
                            ex.getCode(),
                            resolveMessage(ex.getMessage()),
                            java.util.Map.of("retryAfterMinutes", retryAfterMinutes));
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(body);
        }

        // 未锁定态的凭据错误：401 + data.remainingAttempts（只回带「本请求人自己的」剩余次数）。
        // 这个数由对方自己的这一次失败推导即得（试一次少一次），既不给库内信息，也不构成
        // 账号存在性信号——存在 / 不存在两条路径的计数与信封完全同构。上一轮把它一并藏起来，
        // 唯一后果是让合法用户不知道自己还剩几次、再错会怎样。
        if (Integer.valueOf(ErrorCode.LOGIN_FAILED).equals(ex.getCode())
                && ex.getRemainingAttempts() != null) {
            return ResponseEntity
                    .status(HttpStatus.UNAUTHORIZED)
                    .body(ApiResponse.<Object>error(
                            ex.getCode(),
                            resolveMessage(ex.getMessage()),
                            java.util.Map.of("remainingAttempts", ex.getRemainingAttempts())));
        }

        return ResponseEntity
                .status(HttpStatus.UNAUTHORIZED)
                .body(ApiResponse.error(ex.getCode(), resolveMessage(ex.getMessage())));
    }

    /**
     * 处理授权异常
     */
    @ExceptionHandler(AuthorizationException.class)
    public ResponseEntity<ApiResponse<Void>> handleAuthorizationException(
            AuthorizationException ex, HttpServletRequest request) {
        log.warn("授权异常: {} - {}", request.getRequestURI(), ex.getMessage());
        
        return ResponseEntity
                .status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.error(ex.getCode(), resolveMessage(ex.getMessage())));
    }

    // ==================== 参数校验异常处理 ====================

    /**
     * 处理 @Valid 校验失败异常
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<List<String>>> handleMethodArgumentNotValidException(
            MethodArgumentNotValidException ex, HttpServletRequest request) {
        List<String> errors = ex.getBindingResult()
                .getFieldErrors()
                .stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .collect(Collectors.toList());
        
        log.warn("参数校验失败: {} - {}", request.getRequestURI(), errors);
        
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.PARAM_ERROR, "参数校验失败", errors));
    }

    /**
     * 处理 @Validated 校验失败异常
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<List<String>>> handleConstraintViolationException(
            ConstraintViolationException ex, HttpServletRequest request) {
        List<String> errors = ex.getConstraintViolations()
                .stream()
                .map(ConstraintViolation::getMessage)
                .collect(Collectors.toList());
        
        log.warn("参数校验失败: {} - {}", request.getRequestURI(), errors);
        
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.PARAM_ERROR, "参数校验失败", errors));
    }

    /**
     * 处理缺少 multipart 部件异常。
     *
     * <p>与 {@link MissingServletRequestParameterException} 是两个不同的异常类：
     * 前者管 query/form 参数，后者管 {@code @RequestPart}。只捕获后者时，
     * 「上传模板但没带 {@code file} 部分」会掉进 Spring 的默认错误页 ——
     * 返回 HTML 或非信封 JSON，前端拦截器拿不到 `code`，只能弹一句通用失败。
     * 这里补上，让它与其它 4xx 走同一条信封路径。</p>
     */
    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingServletRequestPartException(
            MissingServletRequestPartException ex, HttpServletRequest request) {
        log.warn("缺少请求部件: {} - {}", request.getRequestURI(), ex.getRequestPartName());

        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.PARAM_ERROR,
                        "缺少必要的文件或参数: " + ex.getRequestPartName()));
    }

    /**
     * 处理缺少请求参数异常
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingServletRequestParameterException(
            MissingServletRequestParameterException ex, HttpServletRequest request) {
        log.warn("缺少请求参数: {} - {}", request.getRequestURI(), ex.getParameterName());
        
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.PARAM_ERROR, 
                        "缺少必要参数: " + ex.getParameterName()));
    }

    /**
     * 处理参数类型不匹配异常
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodArgumentTypeMismatchException(
            MethodArgumentTypeMismatchException ex, HttpServletRequest request) {
        log.warn("参数类型不匹配: {} - {}", request.getRequestURI(), ex.getName());
        
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.PARAM_ERROR, 
                        "参数类型错误: " + ex.getName()));
    }

    /**
     * 处理请求体解析异常
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleHttpMessageNotReadableException(
            HttpMessageNotReadableException ex, HttpServletRequest request) {
        log.warn("请求体解析失败: {} - {}", request.getRequestURI(), ex.getMessage());
        
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.PARAM_ERROR, "请求体格式错误"));
    }

    // ==================== HTTP异常处理 ====================

    /**
     * 处理请求方法不支持异常
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleHttpRequestMethodNotSupportedException(
            HttpRequestMethodNotSupportedException ex, HttpServletRequest request) {
        log.warn("请求方法不支持: {} - {}", request.getRequestURI(), ex.getMethod());
        
        return ResponseEntity
                .status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(ApiResponse.error(ErrorCode.METHOD_NOT_SUPPORTED, 
                        "不支持的请求方法: " + ex.getMethod()));
    }

    /**
     * 处理404异常
     */
    @ExceptionHandler(NoHandlerFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoHandlerFoundException(
            NoHandlerFoundException ex, HttpServletRequest request) {
        log.warn("资源不存在: {}", request.getRequestURI());
        
        return ResponseEntity
                .status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.error(ErrorCode.RESOURCE_NOT_FOUND, resolveMessage(ErrorMessage.RESOURCE_NOT_FOUND)));
    }

    /**
     * 处理静态资源未命中异常（Spring Boot 3.2+ 对未知路径抛 NoResourceFoundException）
     *
     * <p>此前该异常落入通用分支被当作「系统异常」记 ERROR 并返回 500，
     * 使访问错误路径看起来像服务端故障；实际语义应为 404。</p>
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoResourceFoundException(
            NoResourceFoundException ex, HttpServletRequest request) {
        log.warn("请求路径不存在: {}", request.getRequestURI());

        return ResponseEntity
                .status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.error(ErrorCode.RESOURCE_NOT_FOUND, resolveMessage(ErrorMessage.RESOURCE_NOT_FOUND)));
    }

    /**
     * 处理文件上传大小超限异常
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleMaxUploadSizeExceededException(
            MaxUploadSizeExceededException ex, HttpServletRequest request) {
        log.warn("文件大小超限: {}", request.getRequestURI());
        
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.FILE_SIZE_EXCEEDED, resolveMessage(ErrorMessage.FILE_SIZE_EXCEEDED)));
    }

    // ==================== Spring Security异常处理 ====================

    /**
     * 处理认证失败异常 (Spring Security)
     */
    @ExceptionHandler(BadCredentialsException.class)
    public ResponseEntity<ApiResponse<Void>> handleBadCredentialsException(
            BadCredentialsException ex, HttpServletRequest request) {
        log.warn("认证失败: {} - {}", request.getRequestURI(), ex.getMessage());
        
        return ResponseEntity
                .status(HttpStatus.UNAUTHORIZED)
                .body(ApiResponse.error(ErrorCode.LOGIN_FAILED, resolveMessage(ErrorMessage.LOGIN_FAILED)));
    }

    /**
     * 处理访问拒绝异常
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAccessDeniedException(
            AccessDeniedException ex, HttpServletRequest request) {
        log.warn("访问拒绝: {} - {}", request.getRequestURI(), ex.getMessage());
        
        return ResponseEntity
                .status(HttpStatus.FORBIDDEN)
                .body(ApiResponse.error(ErrorCode.PERMISSION_DENIED, resolveMessage(ErrorMessage.PERMISSION_DENIED)));
    }

    // ==================== 并发冲突异常处理 ====================

    /**
     * 处理乐观锁冲突异常（@Version并发更新）
     */
    @ExceptionHandler(ObjectOptimisticLockingFailureException.class)
    public ResponseEntity<ApiResponse<Void>> handleOptimisticLockException(
            ObjectOptimisticLockingFailureException ex, HttpServletRequest request) {
        log.warn("Concurrent modification conflict: {} - {}", request.getRequestURI(), ex.getMessage());
        return ResponseEntity
                .status(HttpStatus.CONFLICT)
                .body(ApiResponse.error(ErrorCode.OPERATION_IN_PROGRESS, "数据已被其他操作修改，请刷新后重试"));
    }

    // ==================== 参数校验异常处理 ====================

    /**
     * 处理非法参数异常（如分页参数越界）
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> handleIllegalArgumentException(
            IllegalArgumentException ex, HttpServletRequest request) {
        log.warn("Illegal argument: {} - {}", request.getRequestURI(), ex.getMessage());
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ApiResponse.error(ErrorCode.PARAM_ERROR, resolveMessage(ex.getMessage())));
    }

    // ==================== 上游依赖异常处理 ====================

    /**
     * 处理 {@link ResponseStatusException}（目前唯一生产者是 CopilotController 的 ML 转发）。
     *
     * <p><b>为什么必须有这个分支（E1 缺陷）</b>：CopilotController 把 ML 服务的 401
     * 与不可达统一翻成 {@code ResponseStatusException(502)} 后抛出。此前本处理器没有
     * 该异常的处理器，于是它落进兜底 {@code Exception} 分支，变成
     * <b>HTTP 500 + code 1000（SYSTEM_ERROR）</b>——与「数据库炸了」完全同款的信封与文案。
     * 而这条 AI 采购建议是交易页进入时自动触发的<b>非阻塞</b>能力，失败时页面依然可用，
     * 用户却被告知系统故障。同时 PRO §8.3 规定的 {@code 6000 ML_SERVICE_UNAVAILABLE}
     * 全仓从未被抛出过，前端也就没有可依赖的「AI 暂不可用」判据。</p>
     *
     * <p><b>为什么用 502/503/504 判定而不是直接全部转 6000</b>：这三个状态码的语义是
     * 「上游依赖没给出有效响应」，与 ML/AI 服务失败一一对应；其它状态码
     * （如 4xx）属于调用方问题，套上 6000 会把「你请求错了」说成「AI 挂了」。
     * 上游给出的 reason 只写日志：里面可能出现 {@code ML_SERVICE_SECRET}
     * 这类部署细节，不得回给终端用户。</p>
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiResponse<Void>> handleResponseStatusException(
            ResponseStatusException ex, HttpServletRequest request) {
        HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
        if (status == null) {
            status = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        log.warn("上游服务异常: {} - {} - {}", request.getRequestURI(), status.value(), ex.getReason());

        if (status == HttpStatus.BAD_GATEWAY
                || status == HttpStatus.SERVICE_UNAVAILABLE
                || status == HttpStatus.GATEWAY_TIMEOUT) {
            // 保持 502/503/504 的传输层语义（上游网关失败），业务码归 6000。
            return ResponseEntity
                    .status(status)
                    .body(ApiResponse.error(ErrorCode.ML_SERVICE_UNAVAILABLE,
                            resolveMessage(ErrorMessage.ML_SERVICE_UNAVAILABLE)));
        }

        // 非上游故障：保留异常声明的状态码，不退回 500 —— 否则 4xx 会被说成系统故障。
        int code = status.is4xxClientError() ? ErrorCode.PARAM_ERROR : ErrorCode.SYSTEM_ERROR;
        String rawReason = ex.getReason();
        String message = rawReason != null && !rawReason.isBlank()
                ? resolveMessage(rawReason)
                : resolveMessage(ErrorMessage.SYSTEM);
        return ResponseEntity.status(status).body(ApiResponse.error(code, message));
    }

    // ==================== 未知异常处理 ====================

    /**
     * 处理所有未捕获的异常
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleException(
            Exception ex, HttpServletRequest request) {
        log.error("系统异常: {} - {}", request.getRequestURI(), ex.getMessage(), ex);
        
        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.error(ErrorCode.SYSTEM_ERROR, resolveMessage(ErrorMessage.SYSTEM)));
    }

    /**
     * 把 {@code error.*} 形式的 i18n 键解析成当前语言的可读文案。
     *
     * <p><b>为什么需要这一步（B 端 error.system 缺陷）</b>：
     * {@link ErrorMessage} 里全是 {@code "error.system"} / {@code "error.login.failed"}
     * 这样的<b>键</b>，而不是文案。{@code MessageUtils} 早已就绪、{@code i18n/messages_*.properties}
     * 也早已写好译文，但本处理器一直把键原样塞进 {@code ApiResponse.message}，
     * 前端又不做二次翻译（{@code api/request.ts} 直接展示后端 message），
     * 于是终端用户看到的是 {@code error.system} 这种原始键。
     *
     * <p>只有以 {@code error.} 开头的串才走解析：业务异常里大量 message 是
     * 中文原文（如「报告已提交，无法修改: 1」），把它们当键去查会查不到、
     * 落到 {@code useCodeAsDefaultMessage} 返回原串，虽不出错但多一次无谓查找。
     */
    private static String resolveMessage(String raw) {
        if (raw == null || !raw.startsWith("error.")) {
            return raw;
        }
        return com.oaiss.chain.util.MessageUtils.getMessage(raw);
    }

    // ==================== 私有辅助方法 ====================

    /**
     * 根据错误码获取HTTP状态码
     */
    private HttpStatus getHttpStatus(Integer code) {
        if (code >= 2000 && code < 3000) {
            // 认证授权错误
            if (code == ErrorCode.PERMISSION_DENIED) {
                return HttpStatus.FORBIDDEN;
            }
            // 业务规则限制（如不能禁用自己的账号）返回 400
            if (code == ErrorCode.CANNOT_DISABLE_SELF
                    || code == ErrorCode.CANNOT_DELETE_SELF
                    || code == ErrorCode.CANNOT_DELETE_ADMIN
                    || code == ErrorCode.ADMIN_USER_TYPE_FORBIDDEN
                    || code == ErrorCode.DELIST_STATE_INVALID) {
                return HttpStatus.BAD_REQUEST;
            }
            return HttpStatus.UNAUTHORIZED;
        } else if (code >= 1000 && code < 2000) {
            // 公共错误
            if (code == ErrorCode.RESOURCE_NOT_FOUND) {
                return HttpStatus.NOT_FOUND;
            }
            return HttpStatus.BAD_REQUEST;
        } else if (code == ErrorCode.ADMISSION_REQUIRED || code == ErrorCode.QUALIFICATION_REQUIRED) {
            // 证书门禁：主体「没有资格执行该操作」，不是请求参数有误。
            // 归到 400 会误导调用方以为改参数就能过，从而无谓重试。
            return HttpStatus.FORBIDDEN;
        }
        return HttpStatus.BAD_REQUEST;
    }
}
