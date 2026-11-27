package com.oaiss.chain.service;

import com.oaiss.chain.entity.RsaKeyPair;
import com.oaiss.chain.repository.RsaKeyPairRepository;
import com.oaiss.chain.security.crypto.RsaSignatureStrategy;
import com.oaiss.chain.security.crypto.SignatureStrategyFactory;
import com.oaiss.chain.security.crypto.Sm2SignatureStrategy;
import com.oaiss.chain.util.AesGcmEncryptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.security.KeyPair;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * AC-1 的锚点测试：验签必须按<b>签名当时的公钥</b>判定，而不是「该用户最新一把」。
 *
 * <p><b>为什么这条测试不能只断言 true：</b>如果它用生产代码去构造输入，
 * 生产代码坏掉时测试会跟着坏 → 变成同义反复。所以它做两件事：</p>
 * <ol>
 *   <li>用测试自己的 crypt 代码确认「这条签名确实只有旧钥能验」（前提锁）；</li>
 *   <li>再断言服务返回 true —— 任何把遍历退回 {@code findLatestByUserId}
 *       的改动都会让第 2 条变红。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class DigitalSignatureServiceHistoryVerificationTest {

    private static final long USER_ID = 2L;

    @Mock
    private RsaKeyPairRepository rsaKeyPairRepository;

    @Mock
    private AesGcmEncryptor aesGcmEncryptor;

    private DigitalSignatureService service;
    private final RsaSignatureStrategy rsa = new RsaSignatureStrategy();

    @BeforeEach
    void setUp() {
        SignatureStrategyFactory factory = new SignatureStrategyFactory(
                List.of(new RsaSignatureStrategy(), new Sm2SignatureStrategy()));
        service = new DigitalSignatureService(rsaKeyPairRepository, aesGcmEncryptor, factory);
    }

    private record SignedKey(RsaKeyPair entity, String data, String signature) {
    }

    private SignedKey signedKey(String data, long id, int version, int status) {
        KeyPair kp = rsa.generateKeyPair();
        RsaKeyPair entity = RsaKeyPair.builder()
                .userId(USER_ID)
                .publicKey(rsa.encodePublicKey(kp.getPublic()))
                .privateKey(rsa.encodePrivateKey(kp.getPrivate()))
                .keyVersion(version)
                .keyStatus(status)
                .keyUsage(3)
                .build();
        entity.setId(id);
        return new SignedKey(entity, data, rsa.sign(data, kp.getPrivate()));
    }

    @Test
    @DisplayName("(a) 旧钥签的报告：只查最新钥判 false，遍历历史钥判 true")
    void verifiesSignatureMadeByRevokedKey() {
        String data = "{\"scope1\":1200,\"scope2\":[]}";
        SignedKey oldKey = signedKey(data, 1L, 1, 0);      // v1，已轮换（revoked）
        SignedKey latest = signedKey(data, 16L, 14, 1);   // v14，active（但没签这份数据）

        // 新实现: findAll 是唯一被调用的仓库方法（strict stub 保证「真的走了遍历」）
        when(rsaKeyPairRepository.findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc(USER_ID))
                .thenReturn(List.of(oldKey.entity(), latest.entity()));
        // lenient：若实现退回「只查最新钥」，这个 stub 会生效并让结果变成 false → 断言红。
        // 用 lenient 是因为新实现不该调用它，strict 会把它判成 unused stub 而红在错误的地方。
        lenient().when(rsaKeyPairRepository.findLatestByUserId(USER_ID))
                .thenReturn(Optional.of(latest.entity()));

        DigitalSignatureService.SignatureVerification result =
                service.verifyAgainstKeyHistory(USER_ID, data, oldKey.signature(), null);

        assertTrue(result.valid(), "旧钥签过的数据必须验得通过——否则每次轮换都把历史报告打成篡改");
        assertEquals(1L, result.keyId(), "必须报出真正命中的那把钥（审计要求）");
        assertEquals(1, result.keyVersion());
        assertEquals(0, result.keyStatus(), "keyStatus=0 就是「历史钥」，UI 据此改文案");
        assertEquals(DigitalSignatureService.VerificationReason.MATCHED, result.reason());
    }

    @Test
    @DisplayName("(a-premise) 同一条签名，用最新钥直接验必须为 false（锁住输入前提，防同义反复）")
    void latestKeyOnlyRejectsTheSameSignature_premise() {
        String data = "{\"scope1\":1200,\"scope2\":[]}";
        SignedKey oldKey = signedKey(data, 1L, 1, 0);
        SignedKey latest = signedKey(data, 16L, 14, 1);

        // 故意不走生产代码：直接用测试自己的策略对象对最新钥验。
        boolean withLatest = rsa.verify(oldKey.data(),
                oldKey.signature(),
                rsa.decodePublicKey(latest.entity().getPublicKey()));
        boolean withOld = rsa.verify(oldKey.data(),
                oldKey.signature(),
                rsa.decodePublicKey(oldKey.entity().getPublicKey()));

        assertFalse(withLatest, "前提失败：这条签名竟然最新钥也能验过，(a) 就会变成同义反复");
        assertTrue(withOld, "前提失败：旧钥本身验不过这条签名，fixture 是坏的");
    }

    @Test
    @DisplayName("软删钥不被采信：与快路径 findById 同口径")
    void softDeletedKeyIsNotAccepted() {
        String data = "{\"scope1\":1200}";
        SignedKey matchingDeleted = signedKey(data, 12L, 1, 0);
        matchingDeleted.entity().setDeleted(true);
        SignedKey liveNonMatching = signedKey(data, 20L, 2, 1);

        // 遍历侧：findAll...DeletedFalse 只会给出未软删的钥；这里刻意把软删钥
        // 混进返回值，验证 isUsableForUser 这一层也拦得住（两道防线必须同口径）。
        when(rsaKeyPairRepository.findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc(USER_ID))
                .thenReturn(List.of(matchingDeleted.entity(), liveNonMatching.entity()));

        DigitalSignatureService.SignatureVerification result =
                service.verifyAgainstKeyHistory(USER_ID, data, matchingDeleted.signature(), null);

        assertFalse(result.valid(), "软删钥不得让验签通过——否则快路径与遍历口径分叉");
        assertNull(result.keyId());
        assertEquals(DigitalSignatureService.VerificationReason.NO_KEY_MATCH_ALL, result.reason());
    }

    @Test
    @DisplayName("声明的 keyId 指向另一用户的钥 → 不得采信，退回遍历")
    void declaredKeyOfAnotherUserIsNotAccepted() {
        String data = "{\"scope1\":1200}";
        SignedKey good = signedKey(data, 3L, 3, 0);
        SignedKey foreign = signedKey(data, 9L, 1, 1);
        foreign.entity().setUserId(3L); // 换属主

        when(rsaKeyPairRepository.findById(9L)).thenReturn(Optional.of(foreign.entity()));
        when(rsaKeyPairRepository.findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc(USER_ID))
                .thenReturn(List.of(good.entity()));

        DigitalSignatureService.SignatureVerification result =
                service.verifyAgainstKeyHistory(USER_ID, data, good.signature(), 9L);

        assertTrue(result.valid());
        assertEquals(3L, result.keyId());
        assertFalse(result.matchedDeclaredKeyId(), "不是声明的钥命中的，必须如实标记");
    }

    @Test
    @DisplayName("该用户一把钥都没有 → NO_KEY_FOR_USER（与「篡改」区分），布尔入口仍抛 5009")
    void noKeyForUserIsDistinctFromTamper() {
        when(rsaKeyPairRepository.findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc(USER_ID))
                .thenReturn(List.of());

        DigitalSignatureService.SignatureVerification result =
                service.verifyAgainstKeyHistory(USER_ID, "{\"scope1\":1}", "c2ln", null);

        assertFalse(result.valid());
        assertEquals(DigitalSignatureService.VerificationReason.NO_KEY_FOR_USER, result.reason());
        // 兼容入口的既有契约：无钥 → rsaKeyPairNotFound（5009），调用方靠它区分
        assertThrows(com.oaiss.chain.exception.BlockchainException.class,
                () -> service.verifySignature(USER_ID, "{\"scope1\":1}", "c2ln"));
    }

    @Test
    @DisplayName("唯一一把钥是脏钥 → KEY_UNUSABLE；布尔入口抛 5006（不是「验签不通过」）")
    void corruptOnlyKeyIsUnusableNotTampered() {
        RsaKeyPair corrupt = RsaKeyPair.builder()
                .userId(USER_ID)
                .publicKey("!!!not-base64!!!")
                .privateKey("x")
                .keyVersion(1)
                .keyStatus(1)
                .keyUsage(3)
                .build();
        corrupt.setId(30L);
        when(rsaKeyPairRepository.findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc(USER_ID))
                .thenReturn(List.of(corrupt));

        DigitalSignatureService.SignatureVerification result =
                service.verifyAgainstKeyHistory(USER_ID, "{\"scope1\":1}", "c2ln", null);

        assertFalse(result.valid());
        assertEquals(DigitalSignatureService.VerificationReason.KEY_UNUSABLE, result.reason(),
                "钥解不开是「验不了」，不是「数据被改过」");
        assertThrows(com.oaiss.chain.exception.BlockchainException.class,
                () -> service.verifySignature(USER_ID, "{\"scope1\":1}", "c2ln"),
                "旧契约：一把能用的钥都没有 → 5006");
    }
}
