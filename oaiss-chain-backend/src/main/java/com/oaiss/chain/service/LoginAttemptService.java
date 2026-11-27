package com.oaiss.chain.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 登录失败尝试与防爆破锁定服务
 * 独立于业务数据库事务，防止登录失败回滚导致计数丢失
 *
 * @author OAISS Team
 */
@Slf4j
@Service
public class LoginAttemptService {

    private static final String LOGIN_FAIL_PREFIX = "login_fail:";
    /**
     * 锁定阈值。对外暴露是为了让「还可再试 N 次」的文案与判据同源：
     * {@code AuthService} 用 {@code MAX_LOGIN_ATTEMPTS - 本次失败累计次数} 算出剩余次数，
     * 若两处各写一个 5，文案与 {@link #isBlocked(String)} 迟早会漂移。
     */
    public static final int MAX_LOGIN_ATTEMPTS = 5;
    private static final long LOCK_DURATION_MINUTES = 15;

    @Autowired(required = false)
    private StringRedisTemplate redisTemplate;

    private final ConcurrentHashMap<String, AttemptEntry> localAttempts = new ConcurrentHashMap<>();

    public LoginAttemptService() {
        this.redisTemplate = null;
    }

    public LoginAttemptService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * 检查用户是否已被锁定
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public boolean isBlocked(String username) {
        if (username == null || username.isBlank()) {
            return false;
        }
        try {
            String countStr = redisTemplate.opsForValue().get(LOGIN_FAIL_PREFIX + username);
            if (countStr != null) {
                int count = Integer.parseInt(countStr);
                return count >= MAX_LOGIN_ATTEMPTS;
            }
        } catch (Exception e) {
            log.warn("Redis unavailable for checking login attempts, fallback to local: {}", e.getMessage());
            AttemptEntry entry = localAttempts.get(username);
            if (entry != null && System.currentTimeMillis() - entry.timestamp < TimeUnit.MINUTES.toMillis(LOCK_DURATION_MINUTES)) {
                return entry.attempts >= MAX_LOGIN_ATTEMPTS;
            }
        }
        return false;
    }

    /**
     * 查询账号还需等待多少分钟才能再次尝试登录。
     *
     * <p><b>为什么需要它：</b>用户被锁后原先只得到一句「登录尝试过于频繁」，不知道要等多久，
     * 只能反复试。把剩余时间随错误响应返回，前端才能渲染「还需等待 N 分钟」。</p>
     *
     * <p><b>不变式（由调用方 + 本方法共同保证）：</b>只要 {@link #isBlocked(String)} 为 true，
     * 本方法返回必然 &gt;= 1，绝不出现「还需等待 0 分钟」；反之未锁定时返回 0。</p>
     *
     * <p><b>只读</b>：不写键、不改 TTL，因此不影响既有「TTL 只在首次失败时设置」的语义
     * （{@link #recordFailedAttempt(String)}）。锁窗自首次失败起算，所以 N 只会单调递减。</p>
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public long getLockRemainingMinutes(String username) {
        if (username == null || username.isBlank()) {
            return 0L;
        }
        String key = LOGIN_FAIL_PREFIX + username;
        try {
            Long ttlSeconds = redisTemplate.getExpire(key, TimeUnit.SECONDS);
            if (ttlSeconds != null && ttlSeconds > 0) {
                // 向上取整：剩 1 秒也报「1 分钟」，绝不报 0
                return Math.max(1L, (ttlSeconds + 59) / 60);
            }
            if (ttlSeconds != null && ttlSeconds == -1L) {
                // 键存在但无 TTL（异常写入）：按整个锁窗兜底，而不是放行
                return LOCK_DURATION_MINUTES;
            }
            // -2：键已消失（计数已过期）；或 null：探测失败 —— 都看本地视图
            return localRemainingMinutes(username);
        } catch (Exception e) {
            log.warn("Redis unavailable for reading login lock TTL, fallback to local: {}", e.getMessage());
            return localRemainingMinutes(username);
        }
    }

    /**
     * Redis 不可用（或键已消失）时的本地剩余分钟数。
     * 未达阈值、无记录、或已过锁窗一律返回 0，与 {@link #isBlocked(String)} 的本地分支判据一致。
     */
    private long localRemainingMinutes(String username) {
        AttemptEntry entry = localAttempts.get(username);
        if (entry == null || entry.attempts < MAX_LOGIN_ATTEMPTS) {
            return 0L;
        }
        long elapsedMinutes = TimeUnit.MILLISECONDS.toMinutes(System.currentTimeMillis() - entry.timestamp);
        long remaining = LOCK_DURATION_MINUTES - elapsedMinutes;
        return Math.max(0L, remaining);
    }

    /**
     * 记录一次登录失败
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int recordFailedAttempt(String username) {
        if (username == null || username.isBlank()) {
            return 0;
        }
        String key = LOGIN_FAIL_PREFIX + username;
        try {
            Long count = redisTemplate.opsForValue().increment(key);
            if (count != null && count == 1) {
                redisTemplate.expire(key, LOCK_DURATION_MINUTES, TimeUnit.MINUTES);
            }
            int attempts = count != null ? count.intValue() : 1;
            log.warn("Recorded failed login for {}: attempt {}/{}", username, attempts, MAX_LOGIN_ATTEMPTS);
            return attempts;
        } catch (Exception e) {
            log.warn("Redis unavailable for recording login attempt, fallback to local: {}", e.getMessage());
            localAttempts.compute(username, (k, existing) -> {
                long now = System.currentTimeMillis();
                if (existing == null || now - existing.timestamp > TimeUnit.MINUTES.toMillis(LOCK_DURATION_MINUTES)) {
                    return new AttemptEntry(1, now);
                }
                return new AttemptEntry(existing.attempts + 1, now);
            });
            AttemptEntry entry = localAttempts.get(username);
            return entry != null ? entry.attempts : 1;
        }
    }

    /**
     * 清除登录失败计数（登录成功后调用）
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void clearFailedAttempts(String username) {
        if (username == null || username.isBlank()) {
            return;
        }
        try {
            redisTemplate.delete(LOGIN_FAIL_PREFIX + username);
        } catch (Exception e) {
            log.warn("Redis unavailable for clearing login attempts: {}", e.getMessage());
        }
        localAttempts.remove(username);
    }

    public int getMaxLoginAttempts() {
        return MAX_LOGIN_ATTEMPTS;
    }

    private static class AttemptEntry {
        final int attempts;
        final long timestamp;

        AttemptEntry(int attempts, long timestamp) {
            this.attempts = attempts;
            this.timestamp = timestamp;
        }
    }
}
