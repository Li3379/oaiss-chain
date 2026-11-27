package com.oaiss.chain.constant;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 登录相关 i18n 文案的回归护栏。
 *
 * <p><b>为什么不启动 Spring 上下文：</b>{@code MessageUtils} 的 messageSource 是静态字段，
 * 纯单元测试里为 null，断言不到真实译文。这里直接读 {@code i18n/messages_*.properties}，
 * 把「文案必须说什么」变成可执行断言 —— 这正是上一轮缺失的部分（77 条用例里没有一条
 * 断言过失败次数或第 5 次失败的形态）。</p>
 *
 * <p><b>断言的两组事实：</b></p>
 * <ol>
 *   <li>2001 未锁定态必须同时给出「用户名或密码错误」与「还可再试 N 次」；N=1 时额外说清
 *       「再错即锁定 15 分钟」，中英两侧镜像；</li>
 *   <li>2019 会话吊销的用户侧文案必须保持通用：只陈述「登录状态已失效，请重新登录」，
 *       不写任何具体吊销原因（登出 / 改密 / 管理员删除账号只属于工程注释），也不暗示
 *       系统里并不存在的多端互踢来源。用「与批准文案逐字相等」来钉住，而不是列举禁词——
 *       禁词本身写进仓库就会污染全仓检索。</li>
 * </ol>
 */
@DisplayName("登录失败与会话吊销的用户文案")
class LoginMessageBundleTest {

    private static final String ZH = "messages_zh_CN.properties";
    private static final String EN = "messages_en_US.properties";

    private static Properties load(String file) throws Exception {
        try (InputStream in = LoginMessageBundleTest.class.getClassLoader()
                .getResourceAsStream("i18n/" + file)) {
            assertNotNull(in, "缺少 i18n/" + file);
            Properties props = new Properties();
            try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                props.load(reader);
            }
            return props;
        }
    }

    @Test
    @DisplayName("zh/en 两侧都提供 2001 的「还可再试 N 次」与「最后一次」两个键")
    void bothLocalesProvideRemainingAttemptMessages() throws Exception {
        Properties zh = load(ZH);
        Properties en = load(EN);

        assertTrue(zh.containsKey(ErrorMessage.LOGIN_FAILED_REMAINING));
        assertTrue(zh.containsKey(ErrorMessage.LOGIN_FAILED_LAST));
        assertTrue(en.containsKey(ErrorMessage.LOGIN_FAILED_REMAINING));
        assertTrue(en.containsKey(ErrorMessage.LOGIN_FAILED_LAST));
    }

    @Test
    @DisplayName("2001 中文文案：含「用户名或密码错误」与「还可再试 {0} 次」")
    void zhRemainingAttemptMessageNamesBothFacts() throws Exception {
        String message = load(ZH).getProperty(ErrorMessage.LOGIN_FAILED_REMAINING);

        assertNotNull(message);
        assertTrue(message.contains("用户名或密码错误"), message);
        assertTrue(message.contains("还可再试 {0} 次"), message);
    }

    @Test
    @DisplayName("2001 英文文案：含 invalid username or password 与 {0} attempt(s) remaining")
    void enRemainingAttemptMessageNamesBothFacts() throws Exception {
        String message = load(EN).getProperty(ErrorMessage.LOGIN_FAILED_REMAINING);

        assertNotNull(message);
        assertTrue(message.toLowerCase(Locale.ROOT).contains("invalid username or password"), message);
        assertTrue(message.contains("{0} attempt(s) remaining"), message);
    }

    @Test
    @DisplayName("剩余 1 次时 zh/en 都说清「再错即锁定 15 分钟」，不是只报个数字")
    void lastAttemptMessageStatesTheLockConsequence() throws Exception {
        String zh = load(ZH).getProperty(ErrorMessage.LOGIN_FAILED_LAST);
        String en = load(EN).getProperty(ErrorMessage.LOGIN_FAILED_LAST);

        assertNotNull(zh);
        assertTrue(zh.contains("用户名或密码错误"), zh);
        assertTrue(zh.contains("再错一次"), zh);
        assertTrue(zh.contains("锁定"), zh);
        assertTrue(zh.contains("15 分钟"), zh);

        assertNotNull(en);
        assertTrue(en.toLowerCase(Locale.ROOT).contains("invalid username or password"), en);
        assertTrue(en.contains("lock"), en);
        assertTrue(en.contains("15 minutes"), en);
    }

    @Test
    @DisplayName("2019 用户侧文案保持通用：只陈述失效事实，不写任何具体吊销原因")
    void sessionRevokedCopyStaysGeneric() throws Exception {
        String zh = load(ZH).getProperty(ErrorMessage.SESSION_REVOKED);
        String en = load(EN).getProperty(ErrorMessage.SESSION_REVOKED);

        // 逐字等于批准文案：用户拿到具体原因也做不了任何决定，原因只属于工程注释
        assertEquals("登录状态已失效，请重新登录", zh);
        assertEquals("Your session is no longer valid. Please sign in again.", en);

        // 401 正文不得写出具体触发原因，也不得暗示账号在别处被使用
        for (String reason : new String[]{"登出", "改密", "管理员", "设备"}) {
            assertFalse(zh.contains(reason), "zh 401 正文不得含具体原因/来源: " + reason);
        }
        for (String reason : new String[]{"sign out", "signed out", "password change",
                "administrator", "admin", "device"}) {
            assertFalse(en.toLowerCase(Locale.ROOT).contains(reason),
                    "en 401 正文不得含具体原因/来源: " + reason);
        }
    }
}
