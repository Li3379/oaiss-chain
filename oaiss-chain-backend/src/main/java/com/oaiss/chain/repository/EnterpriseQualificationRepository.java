package com.oaiss.chain.repository;

import com.oaiss.chain.entity.EnterpriseQualification;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 企业资格档案 Repository（原 EnterpriseAdmissionRepository，Phase 17 改名）
 *
 * @author OAISS Team
 */
@Repository
public interface EnterpriseQualificationRepository extends JpaRepository<EnterpriseQualification, Long> {

    List<EnterpriseQualification> findByEnterpriseIdAndDeletedFalse(Long enterpriseId);

    /**
     * 按签发时间倒序取该企业的全部证书。
     *
     * <p>调用方（个人资料页 / 企业首页）此前取 {@code list[0]} 判断当前证书状态，
     * 但底层查询无排序——吊销后重新签发时，下标 0 可能仍是那条已吊销的旧记录，
     * 于是页面显示「已吊销」而实际证书有效。</p>
     */
    List<EnterpriseQualification> findByEnterpriseIdAndDeletedFalseOrderByCreatedAtDesc(Long enterpriseId);

    Optional<EnterpriseQualification> findFirstByEnterpriseIdAndStatusAndDeletedFalse(Long enterpriseId, Integer status);

    /**
     * 取该企业最新一张指定状态的证书（门禁判定用，避免无排序列表的首元素不确定性）
     */
    Optional<EnterpriseQualification> findFirstByEnterpriseIdAndStatusAndDeletedFalseOrderByCreatedAtDesc(
            Long enterpriseId, Integer status);

    Page<EnterpriseQualification> findByDeletedFalse(Pageable pageable);

    Page<EnterpriseQualification> findByStatusAndDeletedFalse(Integer status, Pageable pageable);

    boolean existsByCertificateNoAndDeletedFalse(String certificateNo);
}