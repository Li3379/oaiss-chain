package com.oaiss.chain.service.ml;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import com.oaiss.chain.dto.EnterpriseInferenceRequest;
import com.oaiss.chain.dto.EnterpriseInferenceResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.CreditScore;
import com.oaiss.chain.entity.EmissionRating;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.exception.AuthorizationException;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.CreditScoreRepository;
import com.oaiss.chain.repository.EmissionRatingRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.TransactionRepository;
import com.oaiss.chain.security.JwtUserDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("EnterpriseInferenceService Unit Tests")
class EnterpriseInferenceServiceTest {

    private static final java.util.List<Integer> AUTHORITATIVE = java.util.List.of(3, 5);

    @Mock
    private MlServiceClient mlServiceClient;

    @Mock
    private EnterpriseRepository enterpriseRepository;

    @Mock
    private CarbonReportRepository carbonReportRepository;

    @Mock
    private CreditScoreRepository creditScoreRepository;

    @Mock
    private EmissionRatingRepository emissionRatingRepository;

    @Mock
    private TransactionRepository transactionRepository;

    private EnterpriseInferenceService service;

    @BeforeEach
    void setUp() {
        service = new EnterpriseInferenceService(
                mlServiceClient, enterpriseRepository, carbonReportRepository,
                creditScoreRepository, emissionRatingRepository, transactionRepository);
    }

    // ==================== 夹具 ====================

    private Enterprise enterprise(Long id, Long userId) {
        Enterprise e = Enterprise.builder()
                .userId(userId)
                .enterpriseName("企业" + id)
                .creditCode("91310000TEST" + id)
                .build();
        e.setId(id);
        e.setDeleted(false);
        return e;
    }

    private JwtUserDetails regulator(String... roles) {
        return JwtUserDetails.builder()
                .userId(900L)
                .username("regulator")
                .userType(3)
                .roles(List.of(roles))
                .enabled(true)
                .build();
    }

    private CarbonReport report(String emission, Integer status, LocalDateTime createdAt) {
        CarbonReport r = new CarbonReport();
        r.setTotalEmission(emission == null ? null : new BigDecimal(emission));
        r.setStatus(status);
        r.setCreatedAt(createdAt);
        return r;
    }

    private EnterpriseInferenceResponse mlResponse(Long enterpriseId) {
        return EnterpriseInferenceResponse.builder()
                .enterpriseId(enterpriseId)
                .complianceStatus("compliant")
                .confidence(0.92)
                .anomalyScore(0.15)
                .isAnomaly(false)
                .riskFactors(Collections.emptyList())
                .modelVersion("1.0.0")
                .build();
    }

    // ==================== ID 口径回归（D-06 / RESEARCH Pitfall 4） ====================

    @Test
    @DisplayName("enterprise.id=1 而 userId=2 时：企业维度查 1L，交易计数用 2L")
    void inferEnterprise_idSemantics_separateEnterpriseAndUserIds() {
        Enterprise e = enterprise(1L, 2L);
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(e));

        CarbonReport r = report("500.0", 3, LocalDateTime.now().minusDays(10));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(1L, AUTHORITATIVE))
                .thenReturn(List.of(r));
        when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(1L)).thenReturn(Optional.empty());
        when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(1L))
                .thenReturn(Collections.emptyList());
        when(transactionRepository.countByUserIdRelated(2L)).thenReturn(5L);
        when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                .thenReturn(mlResponse(1L));

        service.inferEnterprise(1L, regulator("THIRD_PARTY"));

        // 三个企业维度查询用 Enterprise.id
        verify(carbonReportRepository).findByEnterpriseIdAndStatusInAndDeletedFalse(1L, AUTHORITATIVE);
        verify(creditScoreRepository).findByEnterpriseIdAndDeletedFalse(1L);
        verify(emissionRatingRepository).findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(1L);
        // 交易计数用该企业的 userId
        verify(transactionRepository).countByUserIdRelated(2L);
        verify(transactionRepository, never()).countByUserIdRelated(1L);

        ArgumentCaptor<EnterpriseInferenceRequest> captor =
                ArgumentCaptor.forClass(EnterpriseInferenceRequest.class);
        verify(mlServiceClient).inferEnterprise(captor.capture());
        assertEquals(1L, captor.getValue().getEnterpriseId(),
                "ML 请求体里的 enterpriseId 必须是 Enterprise.id，不是 userId");
        assertEquals(5.0, captor.getValue().getTransactionVolume());
    }

    @Test
    @DisplayName("企业不存在（或已逻辑删除）抛 4001")
    void inferEnterprise_notFound_throws4001() {
        when(enterpriseRepository.findById(999L)).thenReturn(Optional.empty());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.inferEnterprise(999L, regulator("ADMIN")));
        assertEquals(4001, ex.getCode());
        verifyNoInteractions(mlServiceClient);
    }

    @Test
    @DisplayName("企业存在但已逻辑删除抛 4001")
    void inferEnterprise_deleted_throws4001() {
        Enterprise deleted = enterprise(3L, 30L);
        deleted.setDeleted(true);
        when(enterpriseRepository.findById(3L)).thenReturn(Optional.of(deleted));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.inferEnterprise(3L, regulator("ADMIN")));
        assertEquals(4001, ex.getCode());
        verifyNoInteractions(mlServiceClient);
    }

    @Test
    @DisplayName("无权威报告抛 3004（空态语义保留）")
    void inferEnterprise_noReports_throws3004() {
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(enterprise(1L, 2L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(1L, AUTHORITATIVE))
                .thenReturn(Collections.emptyList());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.inferEnterprise(1L, regulator("THIRD_PARTY")));
        assertEquals(3004, ex.getCode());
        verifyNoInteractions(mlServiceClient);
    }

    // ==================== 角色纵深防御（注解之外的第二道） ====================

    @Nested
    @DisplayName("角色纵深防御")
    class RoleDefense {

        @Test
        @DisplayName("THIRD_PARTY 任意企业 id 通过")
        void thirdParty_allowed() {
            when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(enterprise(1L, 2L)));
            when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(1L, AUTHORITATIVE))
                    .thenReturn(List.of(report("100.0", 3, LocalDateTime.now())));
            when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(1L)).thenReturn(Optional.empty());
            when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(1L))
                    .thenReturn(Collections.emptyList());
            when(transactionRepository.countByUserIdRelated(2L)).thenReturn(0L);
            when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                    .thenReturn(mlResponse(1L));

            assertNotNull(service.inferEnterprise(1L, regulator("THIRD_PARTY")));
        }

        @Test
        @DisplayName("ADMIN 任意企业 id 通过")
        void admin_allowed() {
            when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(enterprise(1L, 2L)));
            when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(1L, AUTHORITATIVE))
                    .thenReturn(List.of(report("100.0", 3, LocalDateTime.now())));
            when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(1L)).thenReturn(Optional.empty());
            when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(1L))
                    .thenReturn(Collections.emptyList());
            when(transactionRepository.countByUserIdRelated(2L)).thenReturn(0L);
            when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                    .thenReturn(mlResponse(1L));

            assertNotNull(service.inferEnterprise(1L, regulator("ADMIN")));
        }

        @Test
        @DisplayName("ENTERPRISE 调 inferEnterprise 抛 2004，且不查业务数据")
        void enterpriseRole_denied() {
            when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(enterprise(1L, 2L)));

            AuthorizationException ex = assertThrows(AuthorizationException.class,
                    () -> service.inferEnterprise(1L, regulator("ENTERPRISE")));
            assertEquals(2004, ex.getCode());
            verifyNoInteractions(carbonReportRepository, creditScoreRepository,
                    emissionRatingRepository, transactionRepository, mlServiceClient);
        }

        @Test
        @DisplayName("REVIEWER 调 inferEnterprise 抛 2004")
        void reviewerRole_denied() {
            when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(enterprise(1L, 2L)));

            AuthorizationException ex = assertThrows(AuthorizationException.class,
                    () -> service.inferEnterprise(1L, regulator("REVIEWER")));
            assertEquals(2004, ex.getCode());
            verifyNoInteractions(mlServiceClient);
        }

        @Test
        @DisplayName("未登录主体（null）抛 2004")
        void nullUser_denied() {
            when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(enterprise(1L, 2L)));

            assertThrows(AuthorizationException.class,
                    () -> service.inferEnterprise(1L, null));
            verifyNoInteractions(mlServiceClient);
        }
    }

    // ==================== 聚合语义（原有行为保留） ====================

    @Test
    @DisplayName("聚合完整数据并调用 ML")
    void inferEnterprise_validData_returnsResponse() {
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(enterprise(1L, 2L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(1L, AUTHORITATIVE))
                .thenReturn(List.of(report("500.0", 3, LocalDateTime.now().minusDays(10))));

        CreditScore creditScore = new CreditScore();
        creditScore.setScore(80);
        when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(1L))
                .thenReturn(Optional.of(creditScore));
        when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(1L))
                .thenReturn(Collections.emptyList());
        when(transactionRepository.countByUserIdRelated(2L)).thenReturn(5L);
        when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                .thenReturn(mlResponse(1L));

        EnterpriseInferenceResponse response = service.inferEnterprise(1L, regulator("THIRD_PARTY"));

        assertNotNull(response);
        assertEquals(1L, response.getEnterpriseId());
        assertEquals("compliant", response.getComplianceStatus());
        assertEquals(0.92, response.getConfidence());
        assertFalse(response.getIsAnomaly());
    }

    @Test
    @DisplayName("驳回报告计入 complianceFlags")
    void inferEnterprise_rejectedReports_countedAsFlags() {
        when(enterpriseRepository.findById(2L)).thenReturn(Optional.of(enterprise(2L, 20L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(2L, AUTHORITATIVE))
                .thenReturn(List.of(
                        report("200.0", 4, LocalDateTime.now().minusDays(5)),
                        report("100.0", 3, LocalDateTime.now().minusDays(1))));
        when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(2L)).thenReturn(Optional.empty());
        when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(2L))
                .thenReturn(Collections.emptyList());
        when(transactionRepository.countByUserIdRelated(20L)).thenReturn(0L);
        when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                .thenReturn(mlResponse(2L));

        EnterpriseInferenceResponse response = service.inferEnterprise(2L, regulator("THIRD_PARTY"));

        assertNotNull(response);
        ArgumentCaptor<EnterpriseInferenceRequest> captor =
                ArgumentCaptor.forClass(EnterpriseInferenceRequest.class);
        verify(mlServiceClient).inferEnterprise(captor.capture());
        assertEquals(1, captor.getValue().getComplianceFlags());
    }

    @Test
    @DisplayName("信誉分与评级缺失时用默认值")
    void inferEnterprise_missingCreditAndRating_usesDefaults() {
        when(enterpriseRepository.findById(3L)).thenReturn(Optional.of(enterprise(3L, 30L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(3L, AUTHORITATIVE))
                .thenReturn(List.of(report("300.0", 1, LocalDateTime.now())));
        when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(3L)).thenReturn(Optional.empty());
        when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(3L))
                .thenReturn(Collections.emptyList());
        when(transactionRepository.countByUserIdRelated(30L)).thenReturn(2L);
        when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                .thenReturn(mlResponse(3L));

        service.inferEnterprise(3L, regulator("THIRD_PARTY"));

        ArgumentCaptor<EnterpriseInferenceRequest> captor =
                ArgumentCaptor.forClass(EnterpriseInferenceRequest.class);
        verify(mlServiceClient).inferEnterprise(captor.capture());
        assertEquals(50.0, captor.getValue().getCreditScore());
        assertEquals(3.0, captor.getValue().getEmissionRating());
    }

    @Test
    @DisplayName("总排放为 null 的报告不计入排放求和")
    void inferEnterprise_reportsWithNullEmission_handledGracefully() {
        when(enterpriseRepository.findById(4L)).thenReturn(Optional.of(enterprise(4L, 40L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(4L, AUTHORITATIVE))
                .thenReturn(List.of(
                        report(null, 1, LocalDateTime.now()),
                        report("200.0", 1, LocalDateTime.now())));
        when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(4L)).thenReturn(Optional.empty());
        when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(4L))
                .thenReturn(Collections.emptyList());
        when(transactionRepository.countByUserIdRelated(40L)).thenReturn(0L);
        when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                .thenReturn(mlResponse(4L));

        service.inferEnterprise(4L, regulator("THIRD_PARTY"));

        ArgumentCaptor<EnterpriseInferenceRequest> captor =
                ArgumentCaptor.forClass(EnterpriseInferenceRequest.class);
        verify(mlServiceClient).inferEnterprise(captor.capture());
        assertEquals(200.0, captor.getValue().getTotalEmissions());
        assertEquals(100.0, captor.getValue().getAvgEmissionPerReport(),
                "平均值按报告条数摊，null 排放计 0");
    }

    @Test
    @DisplayName("创建时间为 null 的报告回退到 365 天")
    void inferEnterprise_reportsWithNullCreatedAt_handledGracefully() {
        when(enterpriseRepository.findById(5L)).thenReturn(Optional.of(enterprise(5L, 50L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(5L, AUTHORITATIVE))
                .thenReturn(List.of(
                        report("100.0", 1, null),
                        report("200.0", 1, LocalDateTime.now().minusDays(5))));
        when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(5L)).thenReturn(Optional.empty());
        when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(5L))
                .thenReturn(Collections.emptyList());
        when(transactionRepository.countByUserIdRelated(50L)).thenReturn(0L);
        when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                .thenReturn(mlResponse(5L));

        service.inferEnterprise(5L, regulator("THIRD_PARTY"));

        ArgumentCaptor<EnterpriseInferenceRequest> captor =
                ArgumentCaptor.forClass(EnterpriseInferenceRequest.class);
        verify(mlServiceClient).inferEnterprise(captor.capture());
        assertEquals(5, captor.getValue().getDaysSinceLastReport());
    }

    @Test
    @DisplayName("信誉分与评级有值时按其取值")
    void inferEnterprise_withCreditScoreAndEmissionRating_usesValues() {
        when(enterpriseRepository.findById(6L)).thenReturn(Optional.of(enterprise(6L, 60L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(6L, AUTHORITATIVE))
                .thenReturn(List.of(report("500.0", 1, LocalDateTime.now())));

        CreditScore creditScore = new CreditScore();
        creditScore.setScore(85);
        when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(6L))
                .thenReturn(Optional.of(creditScore));

        EmissionRating emissionRating = new EmissionRating();
        emissionRating.setRatingScore(80);
        when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(6L))
                .thenReturn(List.of(emissionRating));
        when(transactionRepository.countByUserIdRelated(60L)).thenReturn(10L);
        when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                .thenReturn(mlResponse(6L));

        service.inferEnterprise(6L, regulator("THIRD_PARTY"));

        ArgumentCaptor<EnterpriseInferenceRequest> captor =
                ArgumentCaptor.forClass(EnterpriseInferenceRequest.class);
        verify(mlServiceClient).inferEnterprise(captor.capture());
        assertEquals(85.0, captor.getValue().getCreditScore());
        assertEquals(4.0, captor.getValue().getEmissionRating());
    }

    @Test
    @DisplayName("status 为 null 的报告不计入 complianceFlags")
    void inferEnterprise_reportWithNullStatus_notCountedAsFlag() {
        when(enterpriseRepository.findById(7L)).thenReturn(Optional.of(enterprise(7L, 70L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(7L, AUTHORITATIVE))
                .thenReturn(List.of(
                        report("100.0", null, LocalDateTime.now()),
                        report("200.0", 3, LocalDateTime.now().minusDays(2))));
        when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(7L)).thenReturn(Optional.empty());
        when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(7L))
                .thenReturn(Collections.emptyList());
        when(transactionRepository.countByUserIdRelated(70L)).thenReturn(0L);
        when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                .thenReturn(mlResponse(7L));

        service.inferEnterprise(7L, regulator("THIRD_PARTY"));

        ArgumentCaptor<EnterpriseInferenceRequest> captor =
                ArgumentCaptor.forClass(EnterpriseInferenceRequest.class);
        verify(mlServiceClient).inferEnterprise(captor.capture());
        assertEquals(0, captor.getValue().getComplianceFlags());
    }

    // ==================== 唯一权威结论 verdict（G-12-3） ====================

    /** 只关心 ML 返回字段，其余聚合输入给最小可用的桩 */
    private EnterpriseInferenceResponse inferWith(EnterpriseInferenceResponse mlReturn) {
        when(enterpriseRepository.findById(8L)).thenReturn(Optional.of(enterprise(8L, 80L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(8L, AUTHORITATIVE))
                .thenReturn(List.of(report("100.0", 3, LocalDateTime.now())));
        when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(8L)).thenReturn(Optional.empty());
        when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(8L))
                .thenReturn(Collections.emptyList());
        when(transactionRepository.countByUserIdRelated(80L)).thenReturn(0L);
        when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                .thenReturn(mlReturn);
        return service.inferEnterprise(8L, regulator("THIRD_PARTY"));
    }

    @Test
    @DisplayName("填充 verdict：compliant 但 isAnomaly=true → anomalous（UAT 实测形态不再自相矛盾）")
    void inferEnterprise_fillsVerdict_anomalousWhenCompliantButAnomalous() {
        EnterpriseInferenceResponse ml = EnterpriseInferenceResponse.builder()
                .enterpriseId(8L)
                .complianceStatus("compliant")
                .confidence(0.9976)
                .anomalyScore(-0.1744)
                .isAnomaly(true)
                .riskFactors(List.of("Anomalous emission pattern detected"))
                .modelVersion("1.0.0")
                .build();

        EnterpriseInferenceResponse response = inferWith(ml);

        assertEquals(com.oaiss.chain.util.InferenceVerdict.ANOMALOUS, response.getVerdict());
        // 原始模型事实不得被改写：它们可追溯，verdict 是叠加结论
        assertEquals("compliant", response.getComplianceStatus());
        assertEquals(Boolean.TRUE, response.getIsAnomaly());
    }

    @Test
    @DisplayName("填充 verdict：modelVersion=fallback 的降级响应 → unknown")
    void inferEnterprise_fillsVerdict_unknownOnFallback() {
        EnterpriseInferenceResponse ml = EnterpriseInferenceResponse.builder()
                .enterpriseId(8L)
                .complianceStatus("unknown")
                .modelVersion("fallback")
                .build();

        EnterpriseInferenceResponse response = inferWith(ml);

        assertEquals(com.oaiss.chain.util.InferenceVerdict.UNKNOWN, response.getVerdict());
    }

    @Test
    @DisplayName("填充 verdict：complianceStatus=at_risk → at_risk")
    void inferEnterprise_fillsVerdict_atRisk() {
        EnterpriseInferenceResponse ml = EnterpriseInferenceResponse.builder()
                .enterpriseId(8L)
                .complianceStatus("at_risk")
                .isAnomaly(false)
                .modelVersion("1.0.0")
                .build();

        EnterpriseInferenceResponse response = inferWith(ml);

        assertEquals(com.oaiss.chain.util.InferenceVerdict.AT_RISK, response.getVerdict());
    }
}
