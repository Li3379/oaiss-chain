package com.oaiss.chain.service;

import com.oaiss.chain.annotation.DistributedLock;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.EnterpriseQualification;
import com.oaiss.chain.enums.QualificationStatusEnum;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.EnterpriseQualificationRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 企业资格档案 Service（原 EnterpriseAdmissionService，Phase 17 改名）
 *
 * <p>公开方法名一律沿用 rename 之前的名字（{@code issueCertificate} /
 * {@code revokeCertificate} / {@code getMyCertificate} / {@code listCertificates}）——
 * 它们表达业务语义，与表名无关；改名会波及 controller 与测试却无收益。</p>
 *
 * <p>{@code issueCertificate} 有两处 D-20-01 口径：签发准入证书时可以同时确定
 * 企业的核算类别（POWER_GEN / POWER_GRID）。类别跟着签发走而不是独立入口，
 * 是因为「发证即确定口径」与准入证书语义一致，且能避免企业信息页与签发页
 * 两个真相源。</p>
 *
 * @author OAISS Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EnterpriseQualificationService {

    private final EnterpriseQualificationRepository enterpriseQualificationRepository;
    private final EnterpriseRepository enterpriseRepository;

    private static final int MAX_CERT_NO_RETRIES = 3;
    /** 与 V19 迁移的 revoke_reason 列宽保持一致 */
    private static final int REVOKE_REASON_MAX_LENGTH = 200;
    /** 证书默认有效期（年），与 V19 迁移的存量回填口径一致 */
    private static final int CERT_VALID_YEARS = 1;
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /**
     * 签发准入证书（不带企业类别）。
     *
     * <p>纯委托重载，<b>刻意不携带任何注解</b>——见
     * {@link #issueCertificate(Long, String)} 的注解归属说明。</p>
     *
     * @param enterpriseId 企业ID
     * @return 签发的资格档案
     */
    public EnterpriseQualification issueCertificate(Long enterpriseId) {
        return issueCertificate(enterpriseId, null);
    }

    /**
     * 签发准入证书，并可选地把企业类别一并写入企业档案。
     *
     * <p><b>为什么类别跟着签发走</b>：发证即确定该企业按哪套口径核算（D-20-01），
     * 避免「企业信息页可改 / 签发时可选」形成两个真相源。</p>
     *
     * <p><b>注解为什么必须在两参方法上</b>（T-20-05）：</p>
     * <ul>
     *   <li>{@code AdminController} 直接调用两参方法，一参重载完全不在调用链上——
     *       注解若留在一参上，两参路径就在无事务、无证书号并发锁的情况下运行；</li>
     *   <li>反过来「一参带注解、内部自调用两参」同样无效：Spring AOP 代理不拦截
     *       类内自调用，事务与锁都会静默失效。</li>
     * </ul>
     *
     * @param enterpriseId      企业ID
     * @param enterpriseCategory 企业类别，可为 null/空串（表示保持原值）；
     *                           合法值仅 POWER_GEN / POWER_GRID
     * @return 签发的资格档案
     */
    @DistributedLock(key = "'cert:enterprise:' + #enterpriseId")
    @Transactional
    public EnterpriseQualification issueCertificate(Long enterpriseId, String enterpriseCategory) {
        // 1. Verify enterprise exists（保留实体引用：类别写入要用）
        Enterprise enterprise = enterpriseRepository.findById(enterpriseId)
                .orElseThrow(() -> BusinessException.notFound("error.enterprise.notFound"));

        // 2. Check duplicate ACTIVE (D-07)
        enterpriseQualificationRepository.findFirstByEnterpriseIdAndStatusAndDeletedFalse(enterpriseId, QualificationStatusEnum.ACTIVE.getCode())
                .ifPresent(existing -> {
                    throw BusinessException.of(ErrorCode.PARAM_ERROR, "error.admission.alreadyActive");
                });

        // 3. 类别合法性判定必须在证书落库之前（T-20-03）：
        //    否则会出现「签发失败但证书已落库」。null / 空白表示「不改类别」，合法。
        String normalizedCategory = normalizeEnterpriseCategory(enterpriseCategory);

        // 4. Generate certificateNo with collision retry (D-04)
        String certNo = generateUniqueCertificateNo();

        // 5. Build and save
        EnterpriseQualification qualification = EnterpriseQualification.builder()
                .enterpriseId(enterpriseId)
                .certificateNo(certNo)
                .issuedDate(LocalDate.now())
                // 有效期与 V19 存量回填口径一致：签发日 + 1 年。
                // 该列此前从不赋值，「到期」语义形同虚设——门禁判过期时永远判不出来。
                .expiryDate(LocalDate.now().plusYears(CERT_VALID_YEARS))
                .status(QualificationStatusEnum.ACTIVE.getCode())
                .build();
        qualification = enterpriseQualificationRepository.save(qualification);

        // 6. 证书已落库之后再写类别：调用方不传类别时完全不碰企业表
        if (normalizedCategory != null) {
            enterprise.setEnterpriseCategory(normalizedCategory);
            enterpriseRepository.save(enterprise);
        }

        log.info("Enterprise admission issued: {} for enterprise {} (category={})",
                certNo, enterpriseId, normalizedCategory);
        return qualification;
    }

    /**
     * 归一化并校验企业类别。
     *
     * <p>null / 空白（含只含空格的输入）返回 {@code null}，表示「保持原有类别」——
     * 这是存量调用方的路径。其余取值只接受 POWER_GEN / POWER_GRID（大小写不敏感，
     * trim 后比较），落库时使用规范化后的全大写形式；任何其他值抛
     * {@code error.admission.invalidCategory}。</p>
     *
     * @param enterpriseCategory 原始输入
     * @return 规范化类别（POWER_GEN / POWER_GRID）或 null
     * @throws BusinessException 取值不在白名单内
     */
    private static String normalizeEnterpriseCategory(String enterpriseCategory) {
        if (enterpriseCategory == null) {
            return null;
        }
        String trimmed = enterpriseCategory.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if ("POWER_GEN".equalsIgnoreCase(trimmed) || "POWER_GRID".equalsIgnoreCase(trimmed)) {
            return trimmed.toUpperCase(java.util.Locale.ROOT);
        }
        throw BusinessException.of(ErrorCode.PARAM_ERROR, "error.admission.invalidCategory");
    }

    /**
     * 吊销准入证书（不记录原因）。
     *
     * @param enterpriseId 企业ID
     */
    @Transactional
    public void revokeCertificate(Long enterpriseId) {
        revokeCertificate(enterpriseId, null);
    }

    /**
     * 吊销准入证书，并留下「何时、为何」的审计痕迹。
     *
     * <p>改造前这里只写 {@code status=2}，既无时间也无原因，事后无法回答
     * 「这张证书是什么时候因为什么被吊销的」。吊销本身已由
     * {@link CertificateGateService} 变成真正生效的业务约束，留痕是配套动作。</p>
     *
     * @param enterpriseId 企业ID
     * @param reason       吊销原因，可为空；超过 200 字符时按列宽截断
     */
    @Transactional
    public void revokeCertificate(Long enterpriseId, String reason) {
        // Find ACTIVE certificate (D-08)
        EnterpriseQualification qualification = enterpriseQualificationRepository
                .findFirstByEnterpriseIdAndStatusAndDeletedFalseOrderByCreatedAtDesc(
                        enterpriseId, QualificationStatusEnum.ACTIVE.getCode())
                .orElseThrow(() -> BusinessException.notFound("error.admission.notFound"));

        qualification.setStatus(QualificationStatusEnum.REVOKED.getCode());
        qualification.setRevokedAt(LocalDateTime.now());
        qualification.setRevokeReason(normalizeReason(reason));
        enterpriseQualificationRepository.save(qualification);
        log.info("Enterprise admission revoked for enterprise {}: reason={}", enterpriseId, qualification.getRevokeReason());
    }

    /** 原因列宽 200；超长直接截断而不是抛错——吊销动作本身不应因备注失败而回滚。 */
    private static String normalizeReason(String reason) {
        if (reason == null) {
            return null;
        }
        String trimmed = reason.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > REVOKE_REASON_MAX_LENGTH
                ? trimmed.substring(0, REVOKE_REASON_MAX_LENGTH)
                : trimmed;
    }

    /**
     * 查询准入证书列表（分页，可选状态筛选）
     *
     * @param status 状态筛选（可选）
     * @param page   页码（从1开始）
     * @param size   每页数量
     * @return 分页结果
     */
    public Page<EnterpriseQualification> listCertificates(Integer status, Integer page, Integer size) {
        if (page == null || page < 1) page = 1;
        if (size == null || size < 1) size = 10;
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        if (status != null) {
            return enterpriseQualificationRepository.findByStatusAndDeletedFalse(status, pageable);
        }
        return enterpriseQualificationRepository.findByDeletedFalse(pageable);
    }

    /**
     * 查询企业自身的准入证书（按创建时间倒序，最新在前）。
     *
     * <p>调用方普遍取 {@code list[0]} 判断「当前证书状态」。此前底层查询无排序，
     * 吊销后重新签发时下标 0 可能仍是已吊销的旧记录，页面会误显示「已吊销」。</p>
     *
     * @param enterpriseId 企业ID
     * @return 该企业的所有准入证书，最新在前
     */
    public List<EnterpriseQualification> getMyCertificate(Long enterpriseId) {
        return enterpriseQualificationRepository
                .findByEnterpriseIdAndDeletedFalseOrderByCreatedAtDesc(enterpriseId);
    }

    /**
     * 生成唯一证书编号: EA-{yyyyMMdd}-{6位随机数字}
     */
    private String generateUniqueCertificateNo() {
        for (int i = 0; i < MAX_CERT_NO_RETRIES; i++) {
            String certNo = String.format("EA-%s-%06d",
                    DATE_FORMAT.format(LocalDate.now()),
                    SECURE_RANDOM.nextInt(1000000));
            if (!enterpriseQualificationRepository.existsByCertificateNoAndDeletedFalse(certNo)) {
                return certNo;
            }
        }
        throw BusinessException.of(ErrorCode.SYSTEM_ERROR, "error.admission.certNoGenerationFailed");
    }
}