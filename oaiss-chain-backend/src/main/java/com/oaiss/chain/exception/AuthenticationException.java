package com.oaiss.chain.exception;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.constant.ErrorMessage;
import com.oaiss.chain.util.MessageUtils;
import lombok.Getter;

/**
 * 认证异常
 * Authentication Exception
 * 
 * @author OAISS Team
 */
@Getter
public class AuthenticationException extends BusinessException {

    /**
     * 账号锁定场景下还需等待的分钟数；其它场景为 {@code null}。
     *
     * <p>单独作为字段而不是塞进 message：因为它是<b>结构化数据</b>，前端要拿它渲染
     * 常驻倒计时提示（{@code data.retryAfterMinutes}），从中文句子里正则抠数字既脆又会被翻译破坏。
     * 该字段<b>不</b>通过新增构造器注入，避免与既有的 {@code (code, message, null)} 调用产生重载歧义。</p>
     */
    private Integer retryAfterMinutes;

    /**
     * 未锁定态登录凭据错误时，本请求人「还可再试几次」；其它场景为 {@code null}。
     *
     * <p>与 {@link #retryAfterMinutes} 同理由：它是结构化数据（{@code data.remainingAttempts}），
     * 从中文句子里抠数字既脆又会被翻译破坏。</p>
     */
    private Integer remainingAttempts;

    public AuthenticationException(Integer code, String message) {
        super(code, message);
    }

    public AuthenticationException(Integer code, String message, Throwable cause) {
        super(code, message, cause);
    }

    // ==================== 静态工厂方法 ====================

    /**
     * 用户未登录
     */
    public static AuthenticationException notLogin() {
        return new AuthenticationException(ErrorCode.USER_NOT_LOGIN, "用户未登录");
    }

    /**
     * Token无效
     */
    public static AuthenticationException tokenInvalid() {
        return new AuthenticationException(ErrorCode.TOKEN_INVALID, "Token无效");
    }

    /**
     * Token已过期
     */
    public static AuthenticationException tokenExpired() {
        return new AuthenticationException(ErrorCode.TOKEN_EXPIRED, "Token已过期，请重新登录");
    }

    /**
     * 账号已禁用
     */
    public static AuthenticationException accountDisabled() {
        return new AuthenticationException(ErrorCode.ACCOUNT_DISABLED, "账号已被禁用");
    }

    /**
     * 验证码错误
     */
    public static AuthenticationException captchaError() {
        return new AuthenticationException(ErrorCode.CAPTCHA_ERROR, "验证码错误");
    }

    /**
     * 验证码已过期
     */
    public static AuthenticationException captchaExpired() {
        return new AuthenticationException(ErrorCode.CAPTCHA_EXPIRED, "验证码已过期");
    }

    /**
     * 登录失败（仅给出文案，不带剩余次数；留给确实没有计数语境的调用方）
     */
    public static AuthenticationException loginFailed(String message) {
        return new AuthenticationException(ErrorCode.LOGIN_FAILED, message);
    }

    /**
     * 未锁定态的登录凭据错误，并告知本请求人自己的剩余尝试次数（&gt;= 1）。
     *
     * <p><b>为什么可以回带次数：</b>剩余次数由「请求者自己刚发生的这一次失败」推导即得，
     * 试一次就少一次，本就在对方掌握之中；它不是库内信息，也不构成账号存在性信号——
     * 账号不存在与密码错误两条路径都会记一次失败并返回完全同构的响应。</p>
     *
     * <p><b>与 2018 的分界（由调用方保证）：</b>本次失败若已让累计次数达到
     * {@link com.oaiss.chain.service.LoginAttemptService#MAX_LOGIN_ATTEMPTS}，调用方必须改抛
     * {@link #loginLocked(long)}（HTTP 429）。此时账号事实上已经锁定，再返 2001 既是对已锁定
     * 账号谎称「只是密码错了」，也会算出「还可再试 0 次」这种自相矛盾的数。</p>
     *
     * @param remainingAttempts 剩余尝试次数（&lt;= 0 会被夹到 1，避免出现 0）
     */
    public static AuthenticationException loginFailed(long remainingAttempts) {
        long remaining = Math.max(1L, remainingAttempts);
        String messageKey = remaining <= 1
                ? ErrorMessage.LOGIN_FAILED_LAST
                : ErrorMessage.LOGIN_FAILED_REMAINING;
        AuthenticationException ex = new AuthenticationException(
                ErrorCode.LOGIN_FAILED,
                MessageUtils.getMessage(messageKey, remaining));
        ex.remainingAttempts = (int) remaining;
        return ex;
    }

    /**
     * 账号已被临时锁定（登录失败次数超限），{@code retryAfterMinutes} 为剩余等待分钟数。
     *
     * <p>不变式：调用方只在 {@code isBlocked == true} 时构造本异常，且传入值至少为 1，
     * 所以用户永远不会看到「还需等待 0 分钟」。</p>
     *
     * @param retryAfterMinutes 剩余等待分钟数（&gt;= 1）
     */
    public static AuthenticationException loginLocked(long retryAfterMinutes) {
        long minutes = Math.max(1L, retryAfterMinutes);
        AuthenticationException ex = new AuthenticationException(
                ErrorCode.LOGIN_LOCKED,
                MessageUtils.getMessage(ErrorMessage.LOGIN_LOCKED, minutes));
        ex.retryAfterMinutes = (int) minutes;
        return ex;
    }

    /**
     * 会话已被全局吊销（登出 / 改密 / 管理员删除账号后旧凭证继续使用）
     *
     * <p>用户侧文案必须保持通用（「登录状态已失效，请重新登录」）：用户拿到具体原因也做不了
     * 任何决定，而 401 正文里写原因会把服务端的吊销策略暴露给持有旧 token 的人。</p>
     */
    public static AuthenticationException sessionRevoked() {
        return new AuthenticationException(
                ErrorCode.SESSION_REVOKED,
                MessageUtils.getMessage(ErrorMessage.SESSION_REVOKED));
    }

    /**
     * IP验证失败
     */
    public static AuthenticationException ipValidationFailed() {
        return new AuthenticationException(ErrorCode.IP_VALIDATION_FAILED, "IP地址验证失败");
    }
}
