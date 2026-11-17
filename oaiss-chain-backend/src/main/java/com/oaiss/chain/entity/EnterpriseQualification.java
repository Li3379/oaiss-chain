package com.oaiss.chain.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDate;

/**
 * 企业资格档案
 * 存储企业获得的准入资格档案（原 enterprise_admission，Phase 17 改名）
 *
 * <p>表名 {@code enterprise_qualification} 与类名一致，不再出现「类名说 A、表名说 B」
 * 的错位。唯一键 {@code uk_enterprise_qualification_certificate_no} 落在
 * {@code certificate_no} 列上；外键 {@code fk_eq_enterprise} 为 CASCADE——企业不存在时
 * 资格档案没有主体可归属。</p>
 *
 * @author OAISS Team
 */
@Entity
@Table(name = "enterprise_qualification")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class EnterpriseQualification extends BaseEntity {

    /**
     * 企业ID（关联enterprise表）
     */
    @Column(name = "enterprise_id", nullable = false)
    private Long enterpriseId;

    /**
     * 证书编号
     */
    @Column(name = "certificate_no", nullable = false, length = 50)
    private String certificateNo;

    /**
     * 签发日期
     */
    @Column(name = "issued_date")
    private LocalDate issuedDate;

    /**
     * 有效期至
     */
    @Column(name = "expiry_date")
    private LocalDate expiryDate;

    /**
     * 证书状态（1-有效, 2-已吊销）
     * @see com.oaiss.chain.enums.QualificationStatusEnum
     */
    @Column(name = "status", nullable = false)
    @Builder.Default
    private Integer status = 1;

    /**
     * 吊销时间（仅吊销时写入，用于审计追溯）
     */
    @Column(name = "revoked_at")
    private java.time.LocalDateTime revokedAt;

    /**
     * 吊销原因（管理员填写，可选）
     */
    @Column(name = "revoke_reason", length = 200)
    private String revokeReason;
}