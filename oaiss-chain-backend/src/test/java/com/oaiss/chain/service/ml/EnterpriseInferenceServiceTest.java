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

    /**
     * 回归（结果真实性 ③）：REQ-AI-03 要求 AI 能力在「历史样本周期不足」时诚实返回
     * {@code ErrorCode 6003 INSUFFICIENT_DATA}。零份权威报告正是最极端的样本不足，
     * 历史实现却抛碳核算模块的 {@code 3004 DATA_MISSING}——同一个 AI 域内的
     * 「样本不足」被拆成两个码，前端按码分流时必然分裂（市场预测用的就是 6003）。
     */
    @Test
    @DisplayName("无权威报告：抛 6003 INSUFFICIENT_DATA，不再借用碳核算模块的 3004")
    void inferEnterprise_noReports_throwsInsufficientData6003() {
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(enterprise(1L, 2L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(1L, AUTHORITATIVE))
                .thenReturn(Collections.emptyList());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.inferEnterprise(1L, regulator("THIRD_PARTY")));

        assertEquals(com.oaiss.chain.constant.ErrorCode.INSUFFICIENT_DATA, ex.getCode(),
                "REQ-AI-03：样本不足必须诚实返回 6003");
        assertNotEquals(com.oaiss.chain.constant.ErrorCode.DATA_MISSING, ex.getCode(),
                "3004 属碳核算模块（数据缺失），不得用于 AI 推理的样本不足");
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
    @DisplayName("驳回报告计入 complianceFlags（权威列表里永远数不到的缺陷）")
    void inferEnterprise_rejectedReports_countedAsFlags() {
        when(enterpriseRepository.findById(2L)).thenReturn(Optional.of(enterprise(2L, 20L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(2L, AUTHORITATIVE))
                .thenReturn(List.of(report("100.0", 3, LocalDateTime.now().minusDays(1))));
        when(carbonReportRepository.countByEnterpriseIdAndStatusInAndDeletedFalse(
                2L, java.util.List.of(com.oaiss.chain.enums.ReportStatusEnum.REJECTED.getCode())))
                .thenReturn(1L);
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

    /**
     * 只关心 ML 返回字段，其余聚合输入给最小可用的桩。
     *
     * <p>信誉分与排放评级必须是**真实取值**：这组用例锁的是「模型字段 → verdict」
     * 的口径，若夹具让关键特征全取默认值，结论会被数据完整度收口成 unknown，
     * 测的就不再是 verdict 映射（结果真实性改造后的必然要求）。</p>
     */
    private EnterpriseInferenceResponse inferWith(EnterpriseInferenceResponse mlReturn) {
        when(enterpriseRepository.findById(8L)).thenReturn(Optional.of(enterprise(8L, 80L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(8L, AUTHORITATIVE))
                .thenReturn(List.of(report("100.0", 3, LocalDateTime.now())));
        CreditScore creditScore = new CreditScore();
        creditScore.setScore(85);
        when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(8L))
                .thenReturn(Optional.of(creditScore));
        EmissionRating rating = new EmissionRating();
        rating.setRatingScore(80);
        when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(8L))
                .thenReturn(List.of(rating));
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

    // ==================== 监管闭环凭证：推断时刻（THIRD_PARTY 提请依据） ====================

    /**
     * 回归（监管闭环出口缺失）：推断响应此前**没有任何时刻字段**。
     *
     * <p><b>缺陷</b>：THIRD_PARTY 不能生成监管线索（D-02：写权限仅 ADMIN），
     * 它的闭环出口是把推断结果这一屏作为「向管理员提请处置」的凭证。
     * 凭证需要可追溯到「什么时候跑的这次推断」，而 {@code EnterpriseInferenceResponse}
     * 只带模型版本，不带时刻——前端只能拿渲染时刻顶替，那是另一件事。
     * 审计追问「这条提请依据是几时的推断」时，界面答不上来。</p>
     *
     * <p><b>为什么修在 service 而不是 Controller</b>：推断时刻是推断动作的事实，
     * 属于编排层；Controller 只透传，不得承载业务逻辑（分层约束）。</p>
     */
    @Test
    @DisplayName("推断响应回填 inferredAt（服务端推断时刻），供监管作为提请凭证")
    void inferEnterprise_fillsInferredAt() {
        java.time.LocalDateTime before = java.time.LocalDateTime.now().minusSeconds(1);

        EnterpriseInferenceResponse response = inferWith(mlResponse(8L));

        java.time.LocalDateTime after = java.time.LocalDateTime.now().plusSeconds(1);
        assertNotNull(response.getInferredAt(), "推断响应必须带推断时刻，否则监管无法把它当作可追溯凭证");
        assertFalse(response.getInferredAt().isBefore(before), "inferredAt 必须是本次推断的时刻，不能是占位常量");
        assertFalse(response.getInferredAt().isAfter(after));
    }

    // ==================== 结果真实性：默认值与降级语义 ====================
    /**
     * 回归（结果真实性 ①）：关键特征大量取默认值时，结论不得与真实数据算出的结论同形。
     *
     * <p><b>缺陷</b>：信誉分缺失填 50、排放评级缺失填 3.0、距上次报告缺失填 365 天。
     * 一家几乎没有数据的企业（无信誉分、无排放评级）仍会被模型判成
     * {@code compliant} / {@code at_risk}，界面上与「用真实数据算出来」的结论一模一样，
     * 用户无从知道它其实是靠三个凭空填的常量得出的。</p>
     *
     * <p><b>口径</b>：三个关键特征里两个及以上取默认值 → 数据不全：结论收口为
     * {@code unknown}（无法判定），并显式回传 {@code dataCompleteness=partial}
     * 与取默认值的特征名。原始 {@code complianceStatus} / {@code isAnomaly} 不改写——
     * 它们是可追溯的模型事实。</p>
     */
    @Test
    @DisplayName("关键特征大多取默认值：结论收口为 unknown，并标注 dataCompleteness=partial")
    void inferEnterprise_mostKeyFeaturesDefaulted_withholdsVerdict() {
        when(enterpriseRepository.findById(9L)).thenReturn(Optional.of(enterprise(9L, 90L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(9L, AUTHORITATIVE))
                .thenReturn(List.of(report("100.0", 3, LocalDateTime.now().minusDays(5))));
        // 信誉分缺失（默认 50）+ 排放评级缺失（默认 3.0）= 3 个关键特征里 2 个取默认值
        when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(9L)).thenReturn(Optional.empty());
        when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(9L))
                .thenReturn(Collections.emptyList());
        when(transactionRepository.countByUserIdRelated(90L)).thenReturn(0L);
        when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                .thenReturn(mlResponse(9L)); // 模型在默认值上乐观地判了 compliant

        EnterpriseInferenceResponse response = service.inferEnterprise(9L, regulator("THIRD_PARTY"));

        assertEquals(com.oaiss.chain.util.InferenceVerdict.UNKNOWN, response.getVerdict(),
                "关键特征大多取默认值时不得给出 compliant / at_risk 这类看似可信的结论");
        assertEquals(com.oaiss.chain.util.InferenceDataQuality.PARTIAL, response.getDataCompleteness(),
                "必须显式标注数据不全，否则界面无法把它与真实数据结论区分开");
        assertTrue(response.getDefaultedFeatures().contains(
                        com.oaiss.chain.util.InferenceDataQuality.FEATURE_CREDIT_SCORE),
                "信誉分取默认值必须被点名，实际: " + response.getDefaultedFeatures());
        assertTrue(response.getDefaultedFeatures().contains(
                        com.oaiss.chain.util.InferenceDataQuality.FEATURE_EMISSION_RATING),
                "排放评级取默认值必须被点名，实际: " + response.getDefaultedFeatures());
        // 原始模型事实不改写：可追溯性不能因为结论被收口而丢失
        assertEquals("compliant", response.getComplianceStatus());
    }

    @Test
    @DisplayName("关键特征齐全时仍按模型结论判定，dataCompleteness=complete（不得一律收口）")
    void inferEnterprise_keyFeaturesPresent_computesVerdict() {
        when(enterpriseRepository.findById(11L)).thenReturn(Optional.of(enterprise(11L, 110L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(11L, AUTHORITATIVE))
                .thenReturn(List.of(report("100.0", 3, LocalDateTime.now().minusDays(5))));
        CreditScore creditScore = new CreditScore();
        creditScore.setScore(88);
        when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(11L))
                .thenReturn(Optional.of(creditScore));
        EmissionRating rating = new EmissionRating();
        rating.setRatingScore(80);
        when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(11L))
                .thenReturn(List.of(rating));
        when(transactionRepository.countByUserIdRelated(110L)).thenReturn(3L);
        when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                .thenReturn(mlResponse(11L));

        EnterpriseInferenceResponse response = service.inferEnterprise(11L, regulator("THIRD_PARTY"));

        assertEquals(com.oaiss.chain.util.InferenceDataQuality.COMPLETE, response.getDataCompleteness());
        assertTrue(response.getDefaultedFeatures().isEmpty());
        assertEquals(com.oaiss.chain.util.InferenceVerdict.COMPLIANT, response.getVerdict());
    }

    /**
     * 回归（结果真实性）：{@code complianceFlags} 此前恒为 0——它统计的「驳回报告」
     * 永远不在「已通过/已上链」的查询结果里，模型规则 {@code compliance_flags >= 3}
     * 因此是一条死规则：数据越差、被驳回越多，喂给模型的「违规标记」却始终是 0，
     * 结果只会比现实更好看。
     */
    @Test
    @DisplayName("已有驳回的报告计入 complianceFlags（此前因查询口径恒为 0）")
    void inferEnterprise_rejectedReportsCountedFromOwnQuery() {
        when(enterpriseRepository.findById(13L)).thenReturn(Optional.of(enterprise(13L, 130L)));
        when(carbonReportRepository.findByEnterpriseIdAndStatusInAndDeletedFalse(13L, AUTHORITATIVE))
                .thenReturn(List.of(report("100.0", 3, LocalDateTime.now().minusDays(5))));
        when(carbonReportRepository.countByEnterpriseIdAndStatusInAndDeletedFalse(
                13L, java.util.List.of(com.oaiss.chain.enums.ReportStatusEnum.REJECTED.getCode())))
                .thenReturn(2L);
        CreditScore creditScore = new CreditScore();
        creditScore.setScore(70);
        when(creditScoreRepository.findByEnterpriseIdAndDeletedFalse(13L))
                .thenReturn(Optional.of(creditScore));
        EmissionRating rating = new EmissionRating();
        rating.setRatingScore(60);
        when(emissionRatingRepository.findByEnterpriseIdAndDeletedFalseOrderByRatingYearDesc(13L))
                .thenReturn(List.of(rating));
        when(transactionRepository.countByUserIdRelated(130L)).thenReturn(0L);
        when(mlServiceClient.inferEnterprise(any(EnterpriseInferenceRequest.class)))
                .thenReturn(mlResponse(13L));

        service.inferEnterprise(13L, regulator("THIRD_PARTY"));

        ArgumentCaptor<EnterpriseInferenceRequest> captor =
                ArgumentCaptor.forClass(EnterpriseInferenceRequest.class);
        verify(mlServiceClient).inferEnterprise(captor.capture());
        assertEquals(2, captor.getValue().getComplianceFlags(),
                "驳回报告数必须真正进入模型特征，否则该风险因子永远是死规则");
    }
}
