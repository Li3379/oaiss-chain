package com.oaiss.chain.service;

import com.oaiss.chain.dto.RsaKeyPairResponse;
import com.oaiss.chain.dto.SignatureResult;
import com.oaiss.chain.entity.RsaKeyPair;
import com.oaiss.chain.exception.BlockchainException;
import com.oaiss.chain.repository.RsaKeyPairRepository;
import com.oaiss.chain.security.crypto.SignatureStrategy;
import com.oaiss.chain.security.crypto.SignatureStrategyFactory;
import com.oaiss.chain.util.AesGcmEncryptor;
import com.oaiss.chain.util.RsaKeyUtil;
import com.oaiss.chain.annotation.DistributedLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 数字签名服务
 * Digital Signature Service
 * 
 * 提供国密 SM2/SM3 与国际 RSA/AES 双轨自适应密钥对管理、碳报告签名、验签、加密解密功能
 * 用于碳核算审核流程中的数据安全保障与司法不可抵赖性
 * 
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DigitalSignatureService {

    private final RsaKeyPairRepository rsaKeyPairRepository;
    private final AesGcmEncryptor aesGcmEncryptor;
    private final SignatureStrategyFactory signatureStrategyFactory;

    /**
     * 密钥有效期（年）
     */
    private static final int KEY_EXPIRY_YEARS = 2;

    /**
     * 密钥状态：有效
     */
    private static final int KEY_STATUS_ACTIVE = 1;

    /**
     * 密钥状态：已失效
     */
    private static final int KEY_STATUS_REVOKED = 0;

    /**
     * 密钥状态：已过期
     */
    private static final int KEY_STATUS_EXPIRED = 2;

    // ==================== 密钥管理 ====================

    /**
     * 为用户生成默认算法的密钥对
     */
    @DistributedLock(key = "'keypair:generate:' + #userId", expireTime = 10)
    @Transactional
    public RsaKeyPairResponse generateKeyPair(Long userId) {
        return generateKeyPair(userId, null);
    }

    /**
     * 为用户生成指定算法的密钥对 (RSA / SM2)
     */
    @DistributedLock(key = "'keypair:generate:' + #userId", expireTime = 10)
    @Transactional
    public RsaKeyPairResponse generateKeyPair(Long userId, String algorithmType) {
        log.info("Generating key pair for user: {}, algorithm: {}", userId, algorithmType);

        if (rsaKeyPairRepository.existsByUserIdAndDeletedFalse(userId)) {
            log.warn("User already has an active key pair: {}", userId);
            // 将旧密钥标记为失效
            revokeKeyPair(userId);
        }

        try {
            SignatureStrategy strategy = signatureStrategyFactory.getStrategy(algorithmType);
            KeyPair keyPair = strategy.generateKeyPair();
            String publicKeyBase64 = strategy.encodePublicKey(keyPair.getPublic());
            String privateKeyBase64 = strategy.encodePrivateKey(keyPair.getPrivate());

            // 计算密钥版本（获取最新版本号）
            Integer latestVersion = rsaKeyPairRepository.findLatestByUserId(userId)
                    .map(RsaKeyPair::getKeyVersion)
                    .orElse(0);
            Integer newVersion = latestVersion + 1;

            // 创建密钥对实体（私钥加密存储）
            RsaKeyPair rsaKeyPairEntity = RsaKeyPair.builder()
                    .userId(userId)
                    .publicKey(publicKeyBase64)
                    .privateKey(aesGcmEncryptor.encrypt(privateKeyBase64))
                    .encrypted(true)
                    .keyStatus(KEY_STATUS_ACTIVE)
                    .expiresAt(LocalDateTime.now().plusYears(KEY_EXPIRY_YEARS))
                    .keyVersion(newVersion)
                    .keyUsage(3) // 通用用途
                    .build();

            rsaKeyPairEntity = rsaKeyPairRepository.save(rsaKeyPairEntity);
            log.info("Key pair generated successfully for user: {}, version: {}, algo: {}",
                    userId, newVersion, strategy.getAlgorithmType());

            return toResponse(rsaKeyPairEntity);
        } catch (Exception e) {
            log.error("Key pair generation failed for user {}: {}", userId, e.getMessage());
            throw BlockchainException.rsaKeyGenerationFailed(e.getMessage());
        }
    }

    /**
     * 撤销用户密钥对
     * Revoke user's key pair
     * 
     * @param userId 用户ID
     */
    @Transactional
    public void revokeKeyPair(Long userId) {
        log.info("Revoking RSA key pair for user: {}", userId);
        
        rsaKeyPairRepository.findLatestByUserId(userId)
                .ifPresent(keyPair -> {
                    keyPair.setKeyStatus(KEY_STATUS_REVOKED);
                    rsaKeyPairRepository.save(keyPair);
                    log.info("RSA key pair revoked for user: {}", userId);
                });
    }

    /**
     * 获取用户密钥对信息
     * Get user's key pair information
     * 
     * @param userId 用户ID
     * @return 密钥对响应DTO
     * @throws BlockchainException 如果密钥对不存在
     */
    public RsaKeyPairResponse getKeyPair(Long userId) {
        RsaKeyPair keyPair = rsaKeyPairRepository.findLatestByUserId(userId)
                .orElse(null);

        if (keyPair == null) {
            return null;
        }

        // 先标记过期密钥（事务写入），再校验状态
        markExpiredKeys(userId);

        // 重新获取更新后的密钥对
        keyPair = rsaKeyPairRepository.findLatestByUserId(userId)
                .orElse(null);

        if (keyPair == null) {
            return null;
        }

        return toResponse(keyPair);
    }

    // ==================== 签名与验签 ====================

    /**
     * 对碳报告数据进行签名
     * Sign carbon report data
     * 
     * @param userId 用户ID（企业用户）
     * @param reportData 报告数据（JSON字符串）
     * @return 签名结果DTO
     * @throws BlockchainException 如果签名失败
     */
    public SignatureResult signReport(Long userId, String reportData) {
        log.info("Signing report data for user: {}", userId);

        RsaKeyPair keyPair = rsaKeyPairRepository.findLatestByUserId(userId)
                .orElseThrow(() -> BlockchainException.rsaKeyPairNotFound(userId));

        // 先标记过期密钥（事务写入），再校验状态
        markExpiredKeys(userId);
        keyPair = rsaKeyPairRepository.findLatestByUserId(userId)
                .orElseThrow(() -> BlockchainException.rsaKeyPairNotFound(userId));

        validateKeyStatus(keyPair);

        try {
            // 解密并解码私钥（策略自适应）
            SignatureStrategy strategy = resolveStrategy(keyPair.getPublicKey());
            PrivateKey privateKey = strategy.decodePrivateKey(aesGcmEncryptor.decrypt(keyPair.getPrivateKey()));

            String signature = strategy.sign(reportData, privateKey);

            log.info("Report data signed successfully for user: {}, algo: {}", userId, strategy.getSignatureAlgorithm());

            return SignatureResult.builder()
                    .signature(signature)
                    .algorithm(strategy.getSignatureAlgorithm())
                    .timestamp(LocalDateTime.now())
                    .signerId(userId)
                    // 回传「用了哪把钥」：CarbonService 据此写 signature_key_id。
                    // 这是让该列有前向生命周期的唯一来源（否则新报告永久 NULL）。
                    .keyId(keyPair.getId())
                    .build();
        } catch (Exception e) {
            log.error("Report signing failed for user {}: {}", userId, e.getMessage());
            throw BlockchainException.rsaSignFailed(e.getMessage());
        }
    }

    // ==================== 验签信任链（AC-1） ====================

    /**
     * 验签口径。{@code valid=false} 不等于「被篡改」——只有 {@link #NO_KEY_MATCH_ALL}
     * 才是「有钥、但没有任何一把能验过这份数据」，其余两种是「没法判」。
     *
     * <p>把它暴露到 DTO/UI 的意义：密钥被物理删除或全部软删之后，一份<b>没被改过</b>的
     * 报告在旧实现里会落进「验签失败（防篡改异常）」的红色文案——那是一句假陈述，
     * 和本方案要消灭的「列表与弹窗各说一套」是同一类问题。</p>
     */
    public enum VerificationReason {
        /** 至少一把钥验过。 */
        MATCHED,
        /** 报告根本没有签名（CarbonService 侧直接返回，不查库）。 */
        NO_SIGNATURE,
        /** 该用户一把未软删的钥都没有（钥被删除/软删）。 */
        NO_KEY_FOR_USER,
        /** 有钥，但所有钥都验不过——这才是篡改（或载荷规则漂移）的证据。 */
        NO_KEY_MATCH_ALL,
        /** 有钥，但没有任何一把能被解码（脏钥/算法不符），无法判定。 */
        KEY_UNUSABLE,
        /** 验签过程本身抛错（库/解码等基础设施问题），无法判定。 */
        VERIFICATION_ERROR
    }

    /**
     * 验签明细：结论 + 命中的钥 + 判定理由。
     *
     * @param valid              是否验签通过（等价于 reason == MATCHED）
     * @param keyId              命中的钥行 id；未命中为 null
     * @param keyVersion         命中的钥版本；未命中为 null
     * @param keyStatus          命中的钥状态（0 revoked / 1 active / 2 expired）；未命中为 null
     * @param matchedDeclaredKeyId 是否由调用方声明的 keyId 直接命中（true=快路径命中）
     * @param reason             判定理由
     */
    public record SignatureVerification(boolean valid,
                                        Long keyId,
                                        Integer keyVersion,
                                        Integer keyStatus,
                                        boolean matchedDeclaredKeyId,
                                        VerificationReason reason) {

        static SignatureVerification matched(RsaKeyPair key, boolean viaDeclaredKeyId) {
            return new SignatureVerification(true, key.getId(), key.getKeyVersion(),
                    key.getKeyStatus(), viaDeclaredKeyId, VerificationReason.MATCHED);
        }

        static SignatureVerification noMatch(VerificationReason reason) {
            return new SignatureVerification(false, null, null, null, false, reason);
        }
    }

    /**
     * 验证碳报告签名 —— <b>按签名当时的公钥</b>判定，而不是「该用户最新一把」。
     * Verify carbon report signature against the signer's full key history.
     *
     * <p><b>为什么口径必须换（AC-1 根因）：</b>每次 {@code generateKeyPair} 都先
     * {@code revokeKeyPair} 旧钥，而旧实现只取 {@code findLatestByUserId}。
     * 结果是「签名本身全部有效、只是没人拿旧公钥去验」被误报成篡改。
     * 旧公钥本来就在库里，RSA 验签要么过要么不过——用旧钥验过是密码学证明，
     * 不是放宽判据：被改过的数据在任何一把钥下都验不过。</p>
     *
     * <p><b>判定顺序（fail-safe）：</b></p>
     * <ol>
     *   <li>{@code preferredKeyId} 非空 → {@code findById}；命中、属于该用户、
     *       未软删、验签通过 → 立即返回（快路径）。</li>
     *   <li>否则遍历该用户全部未软删的钥（含 key_status=0）。任一通过即有效。
     *       这一步不可省：一个写错、过期或指向已删钥的 keyId <b>不能</b>把真签名
     *       判成篡改。</li>
     *   <li>全部失败 → {@code NO_KEY_MATCH_ALL}（有钥但都验不过）。</li>
     *   <li>该用户无未软删钥 → {@code NO_KEY_FOR_USER}（没法判，不是篡改）。</li>
     * </ol>
     *
     * <p><b>单把钥出错只跳过、绝不当作通过：</b>解码失败/算法不符记 warn 后继续下一把。
     * 把 catch 写成 return true 会让「遍历」退化成「永远通过」，比原来的 bug 更糟。</p>
     *
     * <p><b>被有意放宽的唯一语义：</b>revoked 钥的签名现在算通过（旧实现在
     * 「最新钥恰好是 revoked」时抛 rsaKeyRevoked，但最新钥实际永远是 active，
     * 那是死分支）。这是「该用户是否签过这份数据」的正确答案，不等于放宽防篡改：
     * 本系统<b>没有</b>签名时刻列，因此无法区分「撤销前签的」与「私钥泄露后在撤销后
     * 伪造的」。revoke 在本系统里不是「让历史签名失效」的开关，这一点必须被知晓，
     * 而不是被 guard 测试悄悄固化。</p>
     *
     * <p>纯只读方法，刻意不开启事务：若开启且验签抛 RuntimeException（脏数据解码异常等），
     * 异常穿过事务拦截器时会把外层共享事务标记 rollback-only，即使调用方
     * （审核/待审列表）catch 降级，提交阶段仍报 UnexpectedRollbackException → 500。
     * 无事务后异常按普通语义上抛，由调用方决定降级策略。</p>
     *
     * @param userId         签名者用户ID（报告的 submitterId）
     * @param reportData     签名时的载荷原文（必须由 SignaturePayloads 生成）
     * @param signature      签名（Base64）
     * @param preferredKeyId 调用方声明的钥 id，可为 null（null = 直接遍历）
     * @return 验签明细；{@code valid=false} 时 {@code reason} 说明为什么
     */
    public SignatureVerification verifyAgainstKeyHistory(Long userId, String reportData,
                                                        String signature, Long preferredKeyId) {
        log.info("Verifying signature for user: {} (preferredKeyId={})", userId, preferredKeyId);

        // 1) 快路径：只查一行。命中即返回，**不**去读整段历史——
        //    待审列表每行一次验签，若快路径也拉 14 把钥，等于把列表变成 14×N 次 RSA。
        RsaKeyPair declared = null;
        if (preferredKeyId != null) {
            declared = rsaKeyPairRepository.findById(preferredKeyId).orElse(null);
            if (declared != null && isUsableForUser(declared, userId)) {
                if (Boolean.TRUE.equals(verifyWithKey(declared, reportData, signature))) {
                    log.info("Signature matched declared key: userId={}, keyId={}, v{}",
                            userId, declared.getId(), declared.getKeyVersion());
                    return SignatureVerification.matched(declared, true);
                }
                log.warn("Declared key {} did not verify; falling back to key history for user {}",
                        preferredKeyId, userId);
            } else if (declared != null) {
                log.warn("Declared key {} is deleted or belongs to another user; falling back for user {}",
                        preferredKeyId, userId);
            } else {
                log.warn("Declared key {} not found; falling back to key history for user {}",
                        preferredKeyId, userId);
            }
        }

        // 2) 未命中/无声明 → 遍历该用户全部未软删的钥（含 revoked）
        List<RsaKeyPair> history = rsaKeyPairRepository.findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc(userId);
        return verifyAgainstKeys(userId, reportData, signature, null, null, history);
    }

    /**
     * 同 {@link #verifyAgainstKeyHistory} 的遍历段，但钥由调用方直接提供——供历史回填工具
     * 复用<b>同一份</b>判定逻辑，而无需伪造一个 Repository。
     *
     * <p>这不是「为测试开的洞」：它让「回填的判定」与「生产验签的判定」在结构上
     * 是同一段代码。否则回填就得自己拼一遍遍历，一旦生产口径改了（比如软删钥的处理），
     * 两边静默分叉，而回填的错误表现是「15 份全部未命中」——看起来像数据问题。</p>
     *
     * <p>本方法<b>不带快路径</b>：{@code preferredKeyId} 非空时会先在 {@code declared}
     * 里找一次再退回遍历，语义仍然是 fail-safe。生产入口用的是上面的「先 findById、
     * 再按需 load 历史」版本，所以两者行为一致而 IO 次数不同。</p>
     *
     * @param userId         签名者用户ID
     * @param reportData     签名载荷原文
     * @param signature      签名（Base64）
     * @param preferredKeyId 声明的钥 id（可为 null）
     * @param declared       由 preferredKeyId 查到的钥，可为 null
     * @param history        该用户未软删的全部钥，可为 null/空
     * @return 验签明细
     */
    public SignatureVerification verifyAgainstKeys(Long userId, String reportData, String signature,
                                                   Long preferredKeyId, RsaKeyPair declared,
                                                   List<RsaKeyPair> history) {
        // 1) 快路径：声明的 keyId 命中且验过 → 立即成功。
        //    注意失败时**不返回 false**，而是继续遍历——见方法注释第 2 条。
        if (preferredKeyId != null) {
            if (declared != null && isUsableForUser(declared, userId)) {
                if (verifyWithKey(declared, reportData, signature)) {
                    log.info("Signature matched declared key: userId={}, keyId={}, v{}",
                            userId, declared.getId(), declared.getKeyVersion());
                    return SignatureVerification.matched(declared, true);
                }
                log.warn("Declared key {} did not verify; falling back to key history for user {}",
                        preferredKeyId, userId);
            } else if (declared != null) {
                log.warn("Declared key {} is deleted or belongs to another user; falling back for user {}",
                        preferredKeyId, userId);
            } else {
                log.warn("Declared key {} not found; falling back to key history for user {}",
                        preferredKeyId, userId);
            }
        }

        // 2) 遍历该用户全部未软删的钥（含 revoked）
        if (history == null || history.isEmpty()) {
            log.warn("No key available for user {} — signature cannot be verified", userId);
            return SignatureVerification.noMatch(VerificationReason.NO_KEY_FOR_USER);
        }

        boolean anyDecodable = false;
        for (RsaKeyPair key : history) {
            if (!isUsableForUser(key, userId)) {
                continue;
            }
            Boolean verified = verifyWithKey(key, reportData, signature);
            if (Boolean.TRUE.equals(verified)) {
                log.info("Signature matched historical key: userId={}, keyId={}, v{}, status={}",
                        userId, key.getId(), key.getKeyVersion(), key.getKeyStatus());
                return SignatureVerification.matched(key, false);
            }
            if (Boolean.FALSE.equals(verified)) {
                // 这把钥能解码、只是没验过 → 属于「有钥但都不匹配」而非「钥不可用」
                anyDecodable = true;
            }
        }

        log.warn("Signature did not match any key for user {} ({} keys tried)", userId, history.size());
        return SignatureVerification.noMatch(
                anyDecodable ? VerificationReason.NO_KEY_MATCH_ALL : VerificationReason.KEY_UNUSABLE);
    }

    /**
     * 返回给定钥集合中<b>全部</b>能验过这份数据的钥（顺序同入参）。
     *
     * <p><b>为什么需要「全部」而不是第一个：</b>回填必须能识别「同一份签名被两把钥
     * 同时验过」这种理论上不可能、但数据被复制时会出现的情况——那必须人工看，
     * 不能静默挑一把写进审计列。0 个 = 未命中（不许猜），1 个 = 可写，
     * 2 个以上 = 歧义（不写）。</p>
     *
     * <p>与生产验签共用 {@link #verifyWithKey}：脏钥只会被跳过，绝不会被当成通过。</p>
     *
     * @param userId 签名者用户ID（归属不符的钥会被排除）
     * @param reportData 载荷原文
     * @param signature 签名
     * @param keys 待尝试的钥集合（可含软删钥——调用方决定口径）
     * @return 命中的钥列表，可能为空
     */
    public List<RsaKeyPair> findMatchingKeys(Long userId, String reportData, String signature,
                                             List<RsaKeyPair> keys) {
        List<RsaKeyPair> matched = new java.util.ArrayList<>();
        if (keys == null || keys.isEmpty()) {
            return matched;
        }
        for (RsaKeyPair key : keys) {
            if (!isUsableForUser(key, userId)) {
                continue;
            }
            if (Boolean.TRUE.equals(verifyWithKey(key, reportData, signature))) {
                matched.add(key);
            }
        }
        return matched;
    }

    /**
     * 兼容入口：保留原有布尔语义与两条异常契约。
     *
     * <p>为什么还要保留异常：{@code POST /signature/verify} 的调用方靠
     * 5009（无钥）/ 5006（验签过程出错）区分「这个用户没钥」与「钥读不出来」。
     * 新实现把「逐把钥解不开就跳过」做成默认行为（这是历史钥遍历必须的），
     * 但<b>全部</b>钥都解不开时，对外的回答仍应与旧实现一致：那不是「验签不通过」，
     * 而是「验不了」。两者都会让 UI 显示同一条结论，但 API 语义不同。</p>
     *
     * @return 是否验签通过
     * @throws BlockchainException 该用户一把钥都没有（{@code rsaKeyPairNotFound}，5009）；
     *                             或所有钥都无法用于验签（{@code rsaVerifyFailed}，5006）
     */
    public boolean verifySignature(Long userId, String reportData, String signature) {
        SignatureVerification result = verifyAgainstKeyHistory(userId, reportData, signature, null);
        if (result.reason() == VerificationReason.NO_KEY_FOR_USER) {
            // 保住既有对外契约（DigitalSignatureController 的 5009）：调用方靠这个区分
            // 「这个用户没有钥」与「有钥但验不过」。
            throw BlockchainException.rsaKeyPairNotFound(userId);
        }
        if (result.reason() == VerificationReason.KEY_UNUSABLE) {
            // 与旧实现一致：一把能用的钥都没有时抛「验签过程出错」（5006），
            // 而不是返回 false 让调用方以为数据被改过。
            throw BlockchainException.rsaVerifyFailed("no usable public key for user " + userId);
        }
        return result.valid();
    }

    /**
     * 该钥是否可用于给这个用户的签名验签：未软删、且归属一致。
     *
     * <p>快路径 {@code findById} 不过滤软删，所以这里显式判——遍历侧用的是
     * {@code findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc}，两条路径必须同口径。</p>
     */
    private boolean isUsableForUser(RsaKeyPair key, Long userId) {
        return !Boolean.TRUE.equals(key.getDeleted())
                && key.getUserId() != null
                && key.getUserId().equals(userId);
    }

    /**
     * 单把钥验签。
     *
     * @return {@code TRUE}=验过；{@code FALSE}=能解码但没验过；
     *         {@code null}=这把钥根本无法用于验签（脏钥/算法不符），调用方必须跳过它，
     *         既不能当成通过、也不该据此判「篡改」
     */
    private Boolean verifyWithKey(RsaKeyPair key, String reportData, String signature) {
        try {
            SignatureStrategy strategy = resolveStrategy(key.getPublicKey());
            PublicKey publicKey = strategy.decodePublicKey(key.getPublicKey());
            boolean valid = strategy.verify(reportData, signature, publicKey);
            if (!valid && (key.getKeyStatus() == KEY_STATUS_EXPIRED
                    || (key.getExpiresAt() != null && key.getExpiresAt().isBefore(LocalDateTime.now())))) {
                // 过期钥不阻断验签（历史签名必须可证），但要让它在日志里可见。
                log.warn("Expired key did not verify: keyId={}, userId={}", key.getId(), key.getUserId());
            }
            return valid;
        } catch (Exception e) {
            log.warn("Key {} could not be used for verification (skipped, not treated as valid): {}",
                    key.getId(), e.getMessage());
            return null;
        }
    }

    /**
     * 直接使用公钥字符串与算法类型进行验签（客户端就地签名模式，私钥不经过服务端）
     */
    public boolean verifyDirectSignature(String reportData, String signature, String publicKeyBase64, String algorithmType) {
        log.info("Verifying direct client signature: algo={}", algorithmType);
        try {
            SignatureStrategy strategy = signatureStrategyFactory.getStrategy(algorithmType);
            PublicKey publicKey = strategy.decodePublicKey(publicKeyBase64);
            return strategy.verify(reportData, signature, publicKey);
        } catch (Exception e) {
            log.error("Direct signature verification failed: {}", e.getMessage());
            return false;
        }
    }

    // ==================== 加密与解密 ====================

    /**
     * 为审核员加密数据
     * Encrypt data for reviewer
     * 
     * 使用审核员的公钥加密数据，确保数据传输安全
     * 
     * @param data 待加密的数据
     * @param reviewerId 审核员用户ID
     * @return 加密后的数据（Base64编码）
     * @throws BlockchainException 如果加密失败
     */
    public String encryptForReviewer(String data, Long reviewerId) {
        log.info("Encrypting data for reviewer: {}", reviewerId);

        RsaKeyPair keyPair = rsaKeyPairRepository.findLatestByUserId(reviewerId)
                .orElseThrow(() -> BlockchainException.rsaKeyPairNotFound(reviewerId));

        // 先标记过期密钥（事务写入），再校验状态
        markExpiredKeys(reviewerId);
        keyPair = rsaKeyPairRepository.findLatestByUserId(reviewerId)
                .orElseThrow(() -> BlockchainException.rsaKeyPairNotFound(reviewerId));

        validateKeyStatus(keyPair);

        try {
            // 解码公钥
            PublicKey publicKey = RsaKeyUtil.decodePublicKey(keyPair.getPublicKey());

            // 加密数据
            String encryptedData = RsaKeyUtil.encrypt(data, publicKey);

            log.info("Data encrypted successfully for reviewer: {}", reviewerId);

            return encryptedData;
        } catch (Exception e) {
            log.error("Data encryption failed for reviewer {}: {}", reviewerId, e.getMessage());
            throw BlockchainException.rsaEncryptFailed(e.getMessage());
        }
    }

    /**
     * 审核员解密来自企业的数据
     * Decrypt data from enterprise for reviewer
     * 
     * 使用审核员的私钥解密数据
     * 
     * @param encryptedData 加密的数据（Base64编码）
     * @param reviewerId 审核员用户ID
     * @return 解密后的原始数据
     * @throws BlockchainException 如果解密失败
     */
    public String decryptForReviewer(String encryptedData, Long reviewerId) {
        log.info("Decrypting data for reviewer: {}", reviewerId);

        RsaKeyPair keyPair = rsaKeyPairRepository.findLatestByUserId(reviewerId)
                .orElseThrow(() -> BlockchainException.rsaKeyPairNotFound(reviewerId));

        // 先标记过期密钥（事务写入），再校验状态
        markExpiredKeys(reviewerId);
        keyPair = rsaKeyPairRepository.findLatestByUserId(reviewerId)
                .orElseThrow(() -> BlockchainException.rsaKeyPairNotFound(reviewerId));

        validateKeyStatus(keyPair);

        try {
            // 解密并解码私钥
            PrivateKey privateKey = RsaKeyUtil.decodePrivateKey(aesGcmEncryptor.decrypt(keyPair.getPrivateKey()));

            // 解密数据
            String decryptedData = RsaKeyUtil.decrypt(encryptedData, privateKey);

            log.info("Data decrypted successfully for reviewer: {}", reviewerId);

            return decryptedData;
        } catch (Exception e) {
            log.error("Data decryption failed for reviewer {}: {}", reviewerId, e.getMessage());
            throw BlockchainException.rsaDecryptFailed(e.getMessage());
        }
    }

    /**
     * 企业解密来自审核员的数据
     * Decrypt data from reviewer for enterprise
     * 
     * 使用企业的私钥解密数据
     * 
     * @param encryptedData 加密的数据（Base64编码）
     * @param enterpriseUserId 企业用户ID
     * @return 解密后的原始数据
     * @throws BlockchainException 如果解密失败
     */
    public String decryptForEnterprise(String encryptedData, Long enterpriseUserId) {
        log.info("Decrypting data for enterprise user: {}", enterpriseUserId);

        RsaKeyPair keyPair = rsaKeyPairRepository.findLatestByUserId(enterpriseUserId)
                .orElseThrow(() -> BlockchainException.rsaKeyPairNotFound(enterpriseUserId));

        // 先标记过期密钥（事务写入），再校验状态
        markExpiredKeys(enterpriseUserId);
        keyPair = rsaKeyPairRepository.findLatestByUserId(enterpriseUserId)
                .orElseThrow(() -> BlockchainException.rsaKeyPairNotFound(enterpriseUserId));

        validateKeyStatus(keyPair);

        try {
            // 解密并解码私钥
            PrivateKey privateKey = RsaKeyUtil.decodePrivateKey(aesGcmEncryptor.decrypt(keyPair.getPrivateKey()));

            // 解密数据
            String decryptedData = RsaKeyUtil.decrypt(encryptedData, privateKey);

            log.info("Data decrypted successfully for enterprise user: {}", enterpriseUserId);

            return decryptedData;
        } catch (Exception e) {
            log.error("Data decryption failed for enterprise user {}: {}", enterpriseUserId, e.getMessage());
            throw BlockchainException.rsaDecryptFailed(e.getMessage());
        }
    }

    // ==================== 私有方法 ====================

    /**
     * 标记过期密钥（写入数据库，需要事务）
     * Mark expired keys for a user (DB write, requires transaction)
     *
     * @param userId 用户ID
     */
    @Transactional
    public void markExpiredKeys(Long userId) {
        rsaKeyPairRepository.findLatestByUserId(userId).ifPresent(kp -> {
            if (kp.getExpiresAt() != null && kp.getExpiresAt().isBefore(LocalDateTime.now())
                    && kp.getKeyStatus() != KEY_STATUS_EXPIRED) {
                kp.setKeyStatus(KEY_STATUS_EXPIRED);
                rsaKeyPairRepository.save(kp);
            }
        });
    }

    /**
     * 验证密钥状态（纯检查，不写入数据库）
     * Validate key status (read-only check)
     *
     * @param keyPair 密钥对
     * @throws BlockchainException 如果密钥无效
     */
    private void validateKeyStatus(RsaKeyPair keyPair) {
        // 检查密钥是否已失效
        if (keyPair.getKeyStatus() == KEY_STATUS_REVOKED) {
            throw BlockchainException.rsaKeyRevoked(keyPair.getUserId());
        }

        // 检查密钥是否已过期
        if (keyPair.getExpiresAt() != null && keyPair.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw BlockchainException.rsaKeyExpired(keyPair.getUserId());
        }

        // 检查状态是否为已过期标记
        if (keyPair.getKeyStatus() == KEY_STATUS_EXPIRED) {
            throw BlockchainException.rsaKeyExpired(keyPair.getUserId());
        }
    }

    /**
     * 根据公钥特征解析适用的签名策略 (RSA 或 SM2)
     */
    private SignatureStrategy resolveStrategy(String publicKeyBase64) {
        if (publicKeyBase64 != null && publicKeyBase64.length() < 250) {
            return signatureStrategyFactory.getStrategy("SM2");
        }
        return signatureStrategyFactory.getStrategy("RSA");
    }

    /**
     * Entity转Response
     * Convert entity to response DTO
     * 
     * 注意：不包含私钥信息
     */
    private RsaKeyPairResponse toResponse(RsaKeyPair keyPair) {
        String statusText;
        switch (keyPair.getKeyStatus()) {
            case KEY_STATUS_ACTIVE:
                statusText = "有效";
                break;
            case KEY_STATUS_REVOKED:
                statusText = "已失效";
                break;
            case KEY_STATUS_EXPIRED:
                statusText = "已过期";
                break;
            default:
                statusText = "未知";
        }

        SignatureStrategy strategy = resolveStrategy(keyPair.getPublicKey());

        return RsaKeyPairResponse.builder()
                .id(keyPair.getId())
                .userId(keyPair.getUserId())
                .publicKey(keyPair.getPublicKey())
                .createdAt(keyPair.getCreatedAt())
                .expiresAt(keyPair.getExpiresAt())
                .keyStatus(keyPair.getKeyStatus())
                .keyStatusText(statusText)
                .keyVersion(keyPair.getKeyVersion())
                .keyUsage(keyPair.getKeyUsage())
                .algorithm(strategy != null ? strategy.getAlgorithmType() : "RSA")
                .build();
    }
}
