package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.RsaKeyPair;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.IndustryBenchmarkRepository;
import com.oaiss.chain.repository.ReportChainRecordRepository;
import com.oaiss.chain.repository.ReportReviewHistoryRepository;
import com.oaiss.chain.repository.RsaKeyPairRepository;
import com.oaiss.chain.repository.UserRepository;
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
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * AC-1 守卫：报告侧验签的「keyId 先验、未命中退回遍历」与「篡改必须全钥皆不过」。
 *
 * <p>这些用例跑在 {@link CarbonService} 层而不是服务层，因为本方案最容易写错的两处
 * 都在这一层：</p>
 * <ol>
 *   <li>把「keyId 命中即返回、不命中即 false」写成短路 → 一个写错的 keyId 会把真签名
 *       判成篡改（fail-safe 半句丢失）；</li>
 *   <li>把遍历的 catch 写成 return true（或吞异常当通过）→ 遍历退化成「永远通过」，
 *       比原来的 bug 更糟。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class CarbonServiceReportSignatureTest {

    private static final long USER_ID = 2L;

    @Mock private CarbonReportRepository carbonReportRepository;
    @Mock private EnterpriseRepository enterpriseRepository;
    @Mock private UserRepository userRepository;
    @Mock private CreditScoreService creditScoreService;
    @Mock private EmissionRatingService emissionRatingService;
    @Mock private BlockchainServicePort blockchainService;
    @Mock private CertificateGateService certificateGateService;
    @Mock private QuotaAllocationService quotaAllocationService;
    @Mock private IndustryBenchmarkRepository industryBenchmarkRepository;
    @Mock private CarbonCoinService carbonCoinService;
    @Mock private ReportChainRecordRepository reportChainRecordRepository;
    @Mock private ReportReviewHistoryRepository reportReviewHistoryRepository;
    @Mock private RsaKeyPairRepository rsaKeyPairRepository;
    @Mock private AesGcmEncryptor aesGcmEncryptor;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final RsaSignatureStrategy rsa = new RsaSignatureStrategy();
    private CarbonService carbonService;
    private DigitalSignatureService signatureService;

    @BeforeEach
    void setUp() {
        SignatureStrategyFactory factory = new SignatureStrategyFactory(
                List.of(new RsaSignatureStrategy(), new Sm2SignatureStrategy()));
        // aesGcmEncryptor 不参与验签路径；传 mock 只为满足构造
        signatureService = new DigitalSignatureService(rsaKeyPairRepository, aesGcmEncryptor, factory);
        carbonService = new CarbonService(
                carbonReportRepository,
                enterpriseRepository,
                userRepository,
                objectMapper,
                creditScoreService,
                emissionRatingService,
                blockchainService,
                signatureService,
                certificateGateService,
                quotaAllocationService,
                industryBenchmarkRepository,
                new UnitConversionService(),
                carbonCoinService,
                reportChainRecordRepository,
                reportReviewHistoryRepository);
    }

    private record Key(long id, RsaKeyPair entity) {
    }

    private Key newKey(long id, int version, int status) {
        KeyPair kp = rsa.generateKeyPair();
        RsaKeyPair e = RsaKeyPair.builder()
                .userId(USER_ID)
                .publicKey(rsa.encodePublicKey(kp.getPublic()))
                .privateKey(rsa.encodePrivateKey(kp.getPrivate()))
                .keyVersion(version)
                .keyStatus(status)
                .keyUsage(3)
                .build();
        e.setId(id);
        return new Key(id, e);
    }

    private String sign(Key key, String data) {
        // 测试自己签名：用同一把 crypt 而非生产 signReport，避免自证
        SignatureStrategyFactory f = new SignatureStrategyFactory(List.of(new RsaSignatureStrategy()));
        RsaSignatureStrategy s = (RsaSignatureStrategy) f.getStrategy("RSA");
        return s.sign(data, s.decodePrivateKey(key.entity().getPrivateKey()));
    }

    private CarbonReport report(String emissionData, String signature, Long signatureKeyId) {
        CarbonReport r = CarbonReport.builder()
                .reportNo("CR20260101001")
                .enterpriseId(10L)
                .submitterId(USER_ID)
                .accountingPeriod("2026-Q1")
                .title("测试")
                .reportType(1)
                .emissionData(emissionData)
                .signatureData(signature)
                .signatureKeyId(signatureKeyId)
                .build();
        r.setId(100L);
        return r;
    }

    private static final String DATA = "{\"scope1\":1200,\"scope2\":[]}";

    @Test
    @DisplayName("声明的 keyId 是错的 → 退回遍历并命中真正的那把（fail-safe）")
    void wrongDeclaredKeyIdFallsBackToHistory() {
        Key signerKey = newKey(1L, 1, 0);   // 真正签名的那把（已轮换）
        Key latestKey = newKey(16L, 14, 1); // 最新钥，没签过这份数据
        String signature = sign(signerKey, DATA);

        when(rsaKeyPairRepository.findById(16L)).thenReturn(Optional.of(latestKey.entity()));
        when(rsaKeyPairRepository.findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc(USER_ID))
                .thenReturn(List.of(signerKey.entity(), latestKey.entity()));

        // 报告里声明的是「最新钥」（写错/过期的 keyId）
        DigitalSignatureService.SignatureVerification detail =
                carbonService.verifyReportSignatureDetail(report(DATA, signature, 16L));

        assertTrue(detail.valid(), "写错的 keyId 不能把真签名判成篡改");
        assertEquals(1L, detail.keyId(), "必须报出真正验过的那把钥");
        assertFalse(detail.matchedDeclaredKeyId());
    }

    @Test
    @DisplayName("声明的 keyId 正确 → 走快路径，且不再遍历全量历史")
    void declaredKeyIdIsUsedAsFastPath() {
        Key signerKey = newKey(1L, 1, 0);
        String signature = sign(signerKey, DATA);

        when(rsaKeyPairRepository.findById(1L)).thenReturn(Optional.of(signerKey.entity()));

        DigitalSignatureService.SignatureVerification detail =
                carbonService.verifyReportSignatureDetail(report(DATA, signature, 1L));

        assertTrue(detail.valid());
        assertTrue(detail.matchedDeclaredKeyId());
        verify(rsaKeyPairRepository).findById(1L);
        verify(rsaKeyPairRepository, never()).findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc(anyLong());
    }

    @Test
    @DisplayName("(b) 载荷被篡改 → 任一历史钥都验不过，且 reason 说明是「有钥但都不匹配」")
    void tamperedPayloadFailsUnderEveryKey() {
        Key k1 = newKey(1L, 1, 0);
        Key k2 = newKey(2L, 2, 0);
        Key k3 = newKey(16L, 14, 1);
        String signature = sign(k2, DATA); // 签的是 1200

        // 只改一个值（同长度、同结构）：1200 → 1201
        String tampered = "{\"scope1\":1201,\"scope2\":[]}";

        when(rsaKeyPairRepository.findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc(USER_ID))
                .thenReturn(List.of(k1.entity(), k2.entity(), k3.entity()));

        DigitalSignatureService.SignatureVerification detail =
                carbonService.verifyReportSignatureDetail(report(tampered, signature, null));

        assertFalse(detail.valid(), "篡改必须在任何钥下都不过");
        assertNull(detail.keyId());
        assertEquals(DigitalSignatureService.VerificationReason.NO_KEY_MATCH_ALL, detail.reason());

        // 独立复核（不依赖生产遍历逻辑）
        for (Key k : List.of(k1, k2, k3)) {
            assertFalse(rsa.verify(tampered, signature, rsa.decodePublicKey(k.entity().getPublicKey())),
                    "钥 " + k.id() + " 不该验过被篡改的载荷");
        }
    }

    @Test
    @DisplayName("历史里混进脏钥：好钥照常通过；篡改仍失败（异常绝不能被当成通过）")
    void corruptKeyInHistoryDoesNotMakeVerificationPass() {
        Key good = newKey(1L, 1, 0);
        RsaKeyPair corrupt = RsaKeyPair.builder()
                .userId(USER_ID)
                .publicKey("!!!not-a-valid-public-key!!!")
                .privateKey("x")
                .keyVersion(2)
                .keyStatus(0)
                .keyUsage(3)
                .build();
        corrupt.setId(2L);

        String signature = sign(good, DATA);
        when(rsaKeyPairRepository.findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc(USER_ID))
                .thenReturn(List.of(corrupt, good.entity()));

        assertTrue(carbonService.verifyReportSignatureDetail(report(DATA, signature, null)).valid(),
                "脏钥只应被跳过，不该影响好钥的判定");

        String tampered = "{\"scope1\":1201,\"scope2\":[]}";
        DigitalSignatureService.SignatureVerification bad =
                carbonService.verifyReportSignatureDetail(report(tampered, signature, null));
        assertFalse(bad.valid(), "把 catch 写成 return true 会让这条红——这是最容易被全绿掩盖的退化");
        assertNull(bad.keyId());
    }

    @Test
    @DisplayName("用户只有一把 revoked 钥 → 旧入口返回 true，不抛异常（库里 user 7 的形状）")
    void onlyRevokedKeyStillVerifies() {
        Key only = newKey(12L, 1, 0);
        String signature = sign(only, DATA);
        when(rsaKeyPairRepository.findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc(USER_ID))
                .thenReturn(List.of(only.entity()));

        assertEquals(Boolean.TRUE, carbonService.verifyReportSignature(report(DATA, signature, null)));
    }

    @Test
    @DisplayName("无密钥用户 → reason=NO_KEY_FOR_USER（不是篡改证据）")
    void noKeyUserIsNotReportedAsTamper() {
        when(rsaKeyPairRepository.findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc(USER_ID))
                .thenReturn(List.of());

        DigitalSignatureService.SignatureVerification detail =
                carbonService.verifyReportSignatureDetail(report(DATA, "c2ln", null));

        assertFalse(detail.valid());
        assertEquals(DigitalSignatureService.VerificationReason.NO_KEY_FOR_USER, detail.reason());
    }

    @Test
    @DisplayName("无签名 → null（不是 false），保持既有三态语义")
    void noSignatureStaysNull() {
        assertNull(carbonService.verifyReportSignature(report(DATA, null, null)));
        assertEquals(DigitalSignatureService.VerificationReason.NO_SIGNATURE,
                carbonService.verifyReportSignatureDetail(report(DATA, "  ", null)).reason());
    }
}
