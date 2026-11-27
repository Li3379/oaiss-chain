package com.oaiss.chain.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.CarbonReportSnapshot;
import com.oaiss.chain.dto.BatchCertifyRequest;
import com.oaiss.chain.dto.BatchCertifyResponse;
import com.oaiss.chain.dto.CarbonReportRequest;
import com.oaiss.chain.dto.CarbonReportResponse;
import com.oaiss.chain.dto.MyTodoCountResponse;
import com.oaiss.chain.dto.ReviewRequest;
import com.oaiss.chain.dto.PriorPeriodParamsResponse;
import com.oaiss.chain.dto.SignatureResult;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.User;
import com.oaiss.chain.enums.ReportStatusEnum;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.exception.AuthorizationException;
import com.oaiss.chain.exception.BlockchainException;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.UserRepository;
import com.oaiss.chain.security.JwtUserDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CarbonServiceTest {

    @Mock
    private CarbonReportRepository carbonReportRepository;

    @Mock
    private EnterpriseRepository enterpriseRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private ObjectMapper objectMapper;

    @Mock
    private CreditScoreService creditScoreService;

    @Mock
    private EmissionRatingService emissionRatingService;

    @Mock
    private BlockchainServicePort blockchainService;

    @Mock
    private DigitalSignatureService digitalSignatureService;

    @Mock
    private CertificateGateService certificateGateService;

    // 组件 1：配额发放依赖。既有用例大多不走到审核通过分支，故用 lenient stub
    @Mock
    private QuotaAllocationService quotaAllocationService;

    @Mock
    private com.oaiss.chain.repository.IndustryBenchmarkRepository industryBenchmarkRepository;

    /**
     * 链上双写依赖（REQ-D4-04）。
     *
     * <p><b>不能漏这个 mock：</b>{@code @InjectMocks} 少一个依赖就是 null，
     * 上链成功时会 NPE，被 {@code autoCommitToChain} 的 catch 吞掉后报告停在
     * APPROVED——表现为「上链成功」的用例集体变成「上链失败」，而错误信息指向
     * 一个与被测逻辑无关的字段。
     */
    @Mock
    private com.oaiss.chain.repository.ReportChainRecordRepository reportChainRecordRepository;

    /**
     * 审核事件表依赖（Phase 22 / REQ-S6-03）。
     *
     * <p><b>不能漏这个 mock：</b>{@code @InjectMocks} 少一个依赖就是 null，
     * {@code reviewReport} 写历史时会 NPE。那个 NPE 会被调用方当成「审核失败」，
     * 但根因是测试装配缺失，与被测逻辑无关。
     * 默认返回 {@code Optional.empty()}（= 尚无历史，round_no 从 1 开始），
     * 与真实库上的首次审核一致。</p>
     */
    @Mock
    private com.oaiss.chain.repository.ReportReviewHistoryRepository reportReviewHistoryRepository;

    /**
     * 量级校验依赖的换算服务。
     *
     * <p><b>不能留空 mock：</b>{@code kjPerKgToGjPerT} 返回 null 会让量级判定静默放行
     * （T-13-33），用例就测不出任何越界。setUp 里按真实系数 1000 打桩。</p>
     */
    @Mock
    private UnitConversionService unitConversionService;

    @InjectMocks
    private CarbonService carbonService;

    private JwtUserDetails currentUser;
    private Enterprise testEnterprise;
    private CarbonReport testReport;
    private CarbonReportRequest reportRequest;

    @BeforeEach
    void setUp() {
        // 真实换算（系数恒为 1000）。留空 mock 会返回 null → 量级判定静默放行（T-13-33）。
        lenient().when(unitConversionService.kjPerKgToGjPerT(any()))
                .thenAnswer(inv -> ((BigDecimal) inv.getArgument(0))
                        .divide(new BigDecimal("1000"), 8, java.math.RoundingMode.HALF_UP));
        lenient().when(unitConversionService.tcPerTjToTcPerGj(any()))
                .thenAnswer(inv -> ((BigDecimal) inv.getArgument(0))
                        .divide(new BigDecimal("1000"), 8, java.math.RoundingMode.HALF_UP));

        currentUser = new JwtUserDetails();
        currentUser.setUserId(1L);
        currentUser.setUsername("testuser");

        testEnterprise = Enterprise.builder()
                .userId(1L)
                .enterpriseName("Test Enterprise")
                .build();
        testEnterprise.setId(1L);

        testReport = CarbonReport.builder()
                .reportNo("CR20240101001")
                .enterpriseId(1L)
                .submitterId(1L)
                .accountingPeriod("2024-Q1")
                .title("Test Carbon Report")
                .reportType(1)
                .emissionData("{\"scope1\":2000}")
                .status(ReportStatusEnum.DRAFT.getCode())
                .totalEmission(BigDecimal.ZERO)
                .build();
        testReport.setId(1L);
        testReport.setCreatedAt(LocalDateTime.now());
        testReport.setUpdatedAt(LocalDateTime.now());

        reportRequest = new CarbonReportRequest();
        reportRequest.setAccountingPeriod("2024-Q1");
        reportRequest.setTitle("Test Report");
        reportRequest.setReportType(1);
        reportRequest.setEmissionData("{\"scope1\":2000}");
    }

    @Test
    @DisplayName("create report success")
    void testCreateReportSuccess() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenReturn(testReport);

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);

        assertNotNull(response);
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("create report fails when enterprise missing")
    void testCreateReportFailEnterpriseNotFound() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.empty());

        assertThrows(CarbonException.class, () -> carbonService.createReport(currentUser, reportRequest));
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("submit report success")
    void testSubmitReportSuccess() throws Exception {
        testReport.setStatus(ReportStatusEnum.DRAFT.getCode());
        testReport.setEmissionData("{\"scope1\":2000,\"scope2\":[],\"scope3\":[]}");

        ObjectMapper realMapper = new ObjectMapper();
        var mockNode = realMapper.readTree("{\"scope1\":2000,\"scope2\":[],\"scope3\":[]}");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(any(String.class))).thenReturn(mockNode);
        when(carbonReportRepository.save(any(CarbonReport.class))).thenReturn(testReport);

        CarbonReportResponse response = carbonService.submitReport(currentUser, 1L);

        assertNotNull(response);
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("submitReport-签名成功时报告携带签名")
    void testSubmitReport_signSuccess_setsSignature() throws Exception {
        testReport.setStatus(ReportStatusEnum.DRAFT.getCode());
        testReport.setEmissionData("{\"scope1\":2000,\"scope2\":[],\"scope3\":[]}");

        ObjectMapper realMapper = new ObjectMapper();
        var mockNode = realMapper.readTree("{\"scope1\":2000,\"scope2\":[],\"scope3\":[]}");

        SignatureResult signed = SignatureResult.builder()
                .signature("SIG-BASE64")
                .algorithm("SHA256withRSA")
                .signerId(1L)
                .build();

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(any(String.class))).thenReturn(mockNode);
        when(digitalSignatureService.signReport(1L, testReport.getEmissionData())).thenReturn(signed);
        when(carbonReportRepository.save(any(CarbonReport.class))).thenReturn(testReport);

        CarbonReportResponse response = carbonService.submitReport(currentUser, 1L);

        assertEquals("SIG-BASE64", testReport.getSignatureData());
        assertEquals(ReportStatusEnum.SUBMITTED.getCode(), testReport.getStatus());
        assertNotNull(response);
    }

    @Test
    @DisplayName("submitReport-签名失败跳过签名仍可提交（放行语义，不阻断）")
    void testSubmitReport_signFailure_skipsSignatureAndSubmits() throws Exception {
        testReport.setStatus(ReportStatusEnum.DRAFT.getCode());
        testReport.setEmissionData("{\"scope1\":2000,\"scope2\":[],\"scope3\":[]}");

        ObjectMapper realMapper = new ObjectMapper();
        var mockNode = realMapper.readTree("{\"scope1\":2000,\"scope2\":[],\"scope3\":[]}");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(any(String.class))).thenReturn(mockNode);
        when(digitalSignatureService.signReport(1L, testReport.getEmissionData()))
                .thenThrow(BlockchainException.rsaSignFailed("private key corrupted"));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenReturn(testReport);

        CarbonReportResponse response = carbonService.submitReport(currentUser, 1L);

        assertNull(testReport.getSignatureData());
        assertEquals(ReportStatusEnum.SUBMITTED.getCode(), testReport.getStatus());
        assertNotNull(response);
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("提交碳报告-企业准入证书已吊销时拒绝提交")
    void testSubmitReportBlockedWhenAdmissionRevoked() {
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findByUserId(anyLong())).thenReturn(Optional.of(testEnterprise));
        doThrow(com.oaiss.chain.exception.BusinessException.of(
                com.oaiss.chain.constant.ErrorCode.ADMISSION_REQUIRED, "error.admission.required"))
                .when(certificateGateService).assertEnterpriseAdmitted(anyLong());

        assertThrows(com.oaiss.chain.exception.BusinessException.class,
                () -> carbonService.submitReport(currentUser, 1L));

        // 拒绝必须发生在写库之前：不能让待审列表出现一张由吊销企业背书的报告
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("submit report fails when report missing")
    void testSubmitReportFailReportNotFound() {
        when(carbonReportRepository.findByIdAndDeletedFalse(999L)).thenReturn(Optional.empty());

        assertThrows(CarbonException.class, () -> carbonService.submitReport(currentUser, 999L));
    }

    @Test
    @DisplayName("方案A: 审核通过自动触发上链，存证成功推进至ON_CHAIN并奖励信誉分")
    void testReviewReportSuccess() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "Approved");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-auto-123");

        CarbonReportResponse response = carbonService.reviewReport(currentUser, reviewRequest);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.ON_CHAIN.getCode(), response.getStatus());
        assertEquals("tx-auto-123", response.getBlockchainTxHash());
        verify(blockchainService, times(1)).commitReportSnapshot(any());
        verify(creditScoreService, times(1)).addBonusPoints(eq(1L), eq(5), any(), eq(1L));
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));

        // Phase 22：上链成功必须显式告诉审核员「已上链」，且不得带上失败原因。
        // 加这两条断言的理由：`chainCommitted` 若恒为 null 或恒为 false，
        // 前端会把每次成功审核都渲染成「尚未上链」，而既有断言全绿。
        assertEquals(Boolean.TRUE, response.getChainCommitted());
        assertNull(response.getChainFailureReason(), "成功时不得有失败原因");
    }

    @Test
    @DisplayName("方案A容错: 审核通过自动上链抛异常时保持APPROVED状态，TxHash为null，可供后续certify补救")
    void testReviewReportAutoChainExceptionKeepsApprovedStatus() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "Approved");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(blockchainService.commitReportSnapshot(any()))
                .thenThrow(BlockchainException.connectionFailed("Fabric network timeout"));

        CarbonReportResponse response = carbonService.reviewReport(currentUser, reviewRequest);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.APPROVED.getCode(), response.getStatus());
        assertNull(response.getBlockchainTxHash());
        assertNull(testReport.getBlockchainTxHash());
        verify(blockchainService, times(1)).commitReportSnapshot(any());
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));

        // Phase 22（ROADMAP scope note「autoCommitToChain 不再把上链异常吞成 chained=false」）：
        // 失败必须**可见**。旧实现只写一行后端日志，审核员在界面上只看到「审核完成」，
        // 完全不知道这份报告停在 APPROVED 而未上链。
        assertEquals(Boolean.FALSE, response.getChainCommitted());
        assertNotNull(response.getChainFailureReason(), "上链失败必须带可读原因");
        assertTrue(response.getChainFailureReason().contains("Fabric network timeout"),
                "原因里必须包含原始异常的可读片段，实际: " + response.getChainFailureReason());
    }

    @Test
    @DisplayName("Phase22 驳回不得下发 chainCommitted=false（否则前端渲染成「未能上链、停留在审核通过」）")
    void testReviewReportRejectLeavesChainCommittedNull() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.REJECTED.getCode(), "活动数据凭证不符");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.reviewReport(currentUser, reviewRequest);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.REJECTED.getCode(), response.getStatus());

        // 驳回本就不走上链，`chained` 的初始值 false 不是「尝试失败」。
        // 若把它当上链结果下发，AuditList 的 `chainCommitted === false` 分支会命中，
        // 把正常驳回渲染成「未能上链、报告停留在『审核通过』，请去上链补救」——
        // 报告状态与整改指引双错。因此驳回分支必须留 null。
        assertNull(response.getChainCommitted(),
                "驳回未尝试上链，chainCommitted 必须是 null 而不是 false");
        assertNull(response.getChainFailureReason(), "驳回不得附带上链失败原因");

        // 驳回不得触发链上写入
        verify(blockchainService, never()).commitReportSnapshot(any());
    }

    @Test
    @DisplayName("方案A容错: 审核通过自动上链返回null时保持APPROVED状态，TxHash为null，可供后续certify补救")
    void testReviewReportAutoChainReturnsNullKeepsApprovedStatus() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "Approved");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn(null);

        CarbonReportResponse response = carbonService.reviewReport(currentUser, reviewRequest);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.APPROVED.getCode(), response.getStatus());
        assertNull(response.getBlockchainTxHash());
        assertNull(testReport.getBlockchainTxHash());
        verify(blockchainService, times(1)).commitReportSnapshot(any());
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));

        // D17：上链失败时**不得**发放信用分与评级。
        // 历史实现先加分后上链，导致补救入口 certify 再跑一遍会重复加（+10 而非 +5）。
        verify(creditScoreService, never()).addBonusPoints(any(), any(Integer.class), any(), any());
        verify(emissionRatingService, never()).recalculateYearlyRating(any(), any(), any());
    }

    /**
     * D17 正向用例：上链成功时奖励恰好发放一次。
     * 与上一条失败用例合在一起，锁定「奖励与上链同生共死」的语义。
     */
    @Test
    @DisplayName("D17: 上链成功才发放信用分，且只发放一次")
    void testReviewApproveGrantsRewardOnlyAfterChainSuccess() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        testReport.setSignatureValid(true);
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "Approved");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(i -> i.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-ok-1");

        carbonService.reviewReport(currentUser, reviewRequest);

        verify(creditScoreService, times(1)).addBonusPoints(eq(1L), eq(5), any(), eq(1L));
        verify(emissionRatingService, times(1)).recalculateYearlyRating(any(), any(), any());
    }

    @Test
    @DisplayName("审核失败-数字签名验签失败(篡改数据)时严禁审核通过")
    void testReviewReportFailTamperedSignatureCannotBeApproved() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        testReport.setSignatureData("tampered-signature-data");
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "Approved");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        // 走新的信任链入口：明细比布尔多一个 reason（UI 第三态依赖它）。
        // 这里显式返回 NO_KEY_MATCH_ALL = 「有钥但都验不过」，即篡改证据。
        when(digitalSignatureService.verifyAgainstKeyHistory(any(), any(), eq("tampered-signature-data"), any()))
                .thenReturn(noKeyMatch());

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.reviewReport(currentUser, reviewRequest));
        assertTrue(ex.getMessage().contains("数字签名校验失败"));
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("admin certification pushes approved report on-chain")
    void testCertifyReportSuccess() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setTotalEmission(BigDecimal.TEN);
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.ON_CHAIN.getCode(), "certified");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-123");

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.ON_CHAIN.getCode(), response.getStatus());
        assertEquals("tx-123", response.getBlockchainTxHash());
        verify(blockchainService, times(1)).commitReportSnapshot(any());
        verify(creditScoreService, times(1)).addBonusPoints(eq(1L), eq(5), any(), eq(1L));
        verify(emissionRatingService, times(1)).recalculateYearlyRating(eq(1L), eq("2024"), eq(1L));
    }

    @Test
    @DisplayName("AC-C6: 已上链后重复 certify 不得二次加分、二次提交链上")
    void testCertifyAlreadyOnChainIsIdempotent() {
        // 场景：审核通过已自动上链（方案 A），管理员再点一次「认证」。
        // D17 修的是「先加分后上链」的顺序，但若幂等分支失效，
        // 补救成功的报告再次 certify 会再发一次 +5 信用分且再提交一笔链上交易。
        testReport.setStatus(ReportStatusEnum.ON_CHAIN.getCode());
        testReport.setBlockchainTxHash("tx-already");
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.ON_CHAIN.getCode(), "certified again");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.ON_CHAIN.getCode(), response.getStatus());
        assertEquals("tx-already", response.getBlockchainTxHash());
        // 关键断言：不得重复发放奖励、不得重复上链
        verify(blockchainService, never()).commitReportSnapshot(any());
        verify(creditScoreService, never()).addBonusPoints(any(), any(Integer.class), any(), any());
        verify(emissionRatingService, never()).recalculateYearlyRating(any(), any(), any());
        verify(carbonReportRepository, never()).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("admin certification rejects non-approved report")
    void testCertifyReportFailsWhenStatusInvalid() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.ON_CHAIN.getCode(), "certified");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.certifyReport(currentUser, certificationRequest));
        verify(blockchainService, never()).commitReportSnapshot(any());
    }

    @Test
    @DisplayName("batch certify reports success")
    void testBatchCertifyReportsSuccess() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any())).thenReturn(testReport);
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-batch-1");

        BatchCertifyRequest req = BatchCertifyRequest.builder()
                .reportIds(Arrays.asList(1L))
                .reviewResult(ReportStatusEnum.ON_CHAIN.getCode())
                .reviewComment("batch ok")
                .build();

        BatchCertifyResponse resp = carbonService.batchCertifyReports(currentUser, req);

        assertNotNull(resp);
        assertEquals(1, resp.getTotalCount());
        assertEquals(1, resp.getSuccessCount());
        assertEquals(0, resp.getFailureCount());
        assertEquals(1L, resp.getSuccessReportIds().get(0));
    }

    @Test
    @DisplayName("get report success")
    void testGetReportSuccess() {
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));

        CarbonReportResponse response = carbonService.getReport(currentUser, 1L);

        assertNotNull(response);
        assertEquals("CR20240101001", response.getReportNo());
    }

    @Test
    @DisplayName("已软删除的报告不可再被读取（软删除不得绕过数据隔离）")
    void testGetReportFailWhenSoftDeleted() {
        // 软删除行的主键仍存在于表中，仓库按 deleted=false 过滤后必须返回空
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.empty());

        assertThrows(CarbonException.class, () -> carbonService.getReport(currentUser, 1L));
    }

    @Test
    @DisplayName("企业用户读取他企业报告必须被拒绝（水平越权防护）")
    void testGetReportFailWhenCrossEnterprise() {
        currentUser.setRoles(List.of("ENTERPRISE"));
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        // 报告属于企业 1，当前用户的企业是 2
        Enterprise otherEnterprise = Enterprise.builder().userId(2L).enterpriseName("Other").build();
        otherEnterprise.setId(2L);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(otherEnterprise));

        assertThrows(AuthorizationException.class, () -> carbonService.getReport(currentUser, 1L));
    }

    @Test
    @DisplayName("企业用户删除他企业草稿必须被拒绝（水平越权防护）")
    void testDeleteReportFailWhenCrossEnterprise() {
        currentUser.setRoles(List.of("ENTERPRISE"));
        testReport.setStatus(ReportStatusEnum.DRAFT.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        Enterprise otherEnterprise = Enterprise.builder().userId(2L).enterpriseName("Other").build();
        otherEnterprise.setId(2L);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(otherEnterprise));

        assertThrows(AuthorizationException.class, () -> carbonService.deleteReport(currentUser, 1L));
        verify(carbonReportRepository, never()).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("核查员可跨企业读取报告详情（审阅角色放行）")
    void testGetReportAllowedForReviewerRole() {
        currentUser.setRoles(List.of("REVIEWER"));
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));

        CarbonReportResponse response = carbonService.getReport(currentUser, 1L);

        assertNotNull(response);
        assertEquals("CR20240101001", response.getReportNo());
    }

    @Test
    @DisplayName("已软删除的报告不可再被提交")
    void testSubmitReportFailWhenSoftDeleted() {
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.empty());

        assertThrows(CarbonException.class, () -> carbonService.submitReport(currentUser, 1L));
    }

    @Test
    @DisplayName("get report fails when not found")
    void testGetReportFailNotFound() {
        when(carbonReportRepository.findByIdAndDeletedFalse(999L)).thenReturn(Optional.empty());

        assertThrows(CarbonException.class, () -> carbonService.getReport(currentUser, 999L));
    }

    @Test
    @DisplayName("list reports")
    void testListReports() {
        Page<CarbonReport> page = new PageImpl<>(Arrays.asList(testReport));
        when(carbonReportRepository.search(any(), any(), any(), any(Pageable.class))).thenReturn(page);
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));

        Page<CarbonReportResponse> result = carbonService.listReports(null, null, null, 1, 10);

        assertNotNull(result);
        assertEquals(1, result.getContent().size());
    }

    @Test
    @DisplayName("list my reports")
    void testListMyReports() {
        Page<CarbonReport> page = new PageImpl<>(Arrays.asList(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.searchMyReports(eq(1L), eq(null), eq(null), eq(null), any(Pageable.class))).thenReturn(page);
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));

        Page<CarbonReportResponse> result = carbonService.listMyReports(currentUser, null, null, null, 1, 10);

        assertNotNull(result);
        assertEquals(1, result.getContent().size());
    }

    @Test
    @DisplayName("list my reports with title and accounting period filters")
    void testListMyReportsWithFilters() {
        Page<CarbonReport> page = new PageImpl<>(Arrays.asList(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.searchMyReports(eq(1L), eq(ReportStatusEnum.DRAFT.getCode()), eq("Test"), eq("2024-Q1"), any(Pageable.class)))
                .thenReturn(page);
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));

        Page<CarbonReportResponse> result = carbonService.listMyReports(
                currentUser,
                ReportStatusEnum.DRAFT.getCode(),
                "  Test  ",
                " 2024-Q1 ",
                1,
                10);

        assertNotNull(result);
        assertEquals(1, result.getContent().size());
        verify(carbonReportRepository).searchMyReports(eq(1L), eq(ReportStatusEnum.DRAFT.getCode()), eq("Test"), eq("2024-Q1"), any(Pageable.class));
    }

    // ==================== 工作台待办计数（D-16-02 / T-16-01）====================

    /**
     * 租户安全的核心断言：仓库收到的企业 ID **必须是**从
     * {@code findByUserId(loginUserId)} 派生出来的那一个。
     *
     * <p>用 {@code ArgumentCaptor} 抓实际入参而不是 {@code verify(..., eq(1L))}：
     * 后者只证明「调用时传了 1L」，前者才能证明「这个 1L 来自派生」。
     * 若有人日后给服务方法加一个 {@code enterpriseId} 参数并直接透传，
     * 本用例会在捕获值上失败（T-16-01）。</p>
     */
    @Test
    @DisplayName("count my todo reports derives enterprise id from login user (no caller-supplied id)")
    void testCountMyTodoReportsDerivesEnterpriseId() {
        Enterprise derivedEnterprise = Enterprise.builder()
                .userId(1L)
                .enterpriseName("Derived Enterprise")
                .build();
        derivedEnterprise.setId(777L);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(derivedEnterprise));
        when(carbonReportRepository.countByEnterpriseIdAndStatusInAndDeletedFalse(eq(777L), any()))
                .thenReturn(0L);

        carbonService.countMyTodoReports(currentUser);

        org.mockito.ArgumentCaptor<Long> enterpriseIdCaptor =
                org.mockito.ArgumentCaptor.forClass(Long.class);
        org.mockito.ArgumentCaptor<List<Integer>> statusesCaptor =
                org.mockito.ArgumentCaptor.forClass(List.class);

        verify(carbonReportRepository, times(2))
                .countByEnterpriseIdAndStatusInAndDeletedFalse(enterpriseIdCaptor.capture(), statusesCaptor.capture());

        // 两次调用（草稿一次、驳回一次）都必须拿到派生企业 ID，而不是登录用户 ID 或任何其他值
        assertEquals(List.of(777L, 777L), enterpriseIdCaptor.getAllValues(),
                "repository must receive the enterprise id derived from findByUserId, never a caller-supplied one");

        // 状态实参逐字等于枚举码，源码里不得出现裸字面量 List.of(0, 4)
        List<List<Integer>> capturedStatuses = statusesCaptor.getAllValues();
        assertEquals(2, capturedStatuses.size());
        assertEquals(List.of(ReportStatusEnum.DRAFT.getCode()), capturedStatuses.get(0));
        assertEquals(List.of(ReportStatusEnum.REJECTED.getCode()), capturedStatuses.get(1));
    }

    /**
     * 口径断言：草稿 2 + 驳回 1 → count 3，且拆分与总数自洽。
     *
     * <p>{@code count} 由服务层做加法得出（不是第三次查询），所以这里同时验证
     * 「加法正确」与「只查了两次」——多一次查询就说明有人把合并统计又加回来了。</p>
     */
    @Test
    @DisplayName("count my todo reports returns draft + rejected split and their sum")
    void testCountMyTodoReportsSplitsDraftAndRejected() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.countByEnterpriseIdAndStatusInAndDeletedFalse(
                eq(1L), eq(List.of(ReportStatusEnum.DRAFT.getCode())))).thenReturn(2L);
        when(carbonReportRepository.countByEnterpriseIdAndStatusInAndDeletedFalse(
                eq(1L), eq(List.of(ReportStatusEnum.REJECTED.getCode())))).thenReturn(1L);

        MyTodoCountResponse result = carbonService.countMyTodoReports(currentUser);

        assertNotNull(result);
        assertEquals(3L, result.getCount());
        assertEquals(2L, result.getDraftCount());
        assertEquals(1L, result.getRejectedCount());
        assertEquals(result.getDraftCount() + result.getRejectedCount(), result.getCount(),
                "count must literally be draftCount + rejectedCount (D-16-02)");
        verify(carbonReportRepository, times(2))
                .countByEnterpriseIdAndStatusInAndDeletedFalse(anyLong(), any());
    }

    /**
     * 无关联企业时抛业务异常，**不返回 0**。
     *
     * <p>返回 0 会让工作台显示「0 件待办」，用户据此判断「本期无事可做」；
     * 真相是系统根本不知道这个账号属于哪家企业。异常口径与 {@code listMyReports}
     * 完全一致（同一个 {@code ENTERPRISE_NOT_FOUND}），不新造异常类型。</p>
     */
    @Test
    @DisplayName("count my todo reports fails when current user has no enterprise")
    void testCountMyTodoReportsFailsWhenEnterpriseMissing() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.empty());

        assertThrows(CarbonException.class, () -> carbonService.countMyTodoReports(currentUser));
        verify(carbonReportRepository, never())
                .countByEnterpriseIdAndStatusInAndDeletedFalse(anyLong(), any());
    }

    @Test
    @DisplayName("delete report success")
    void testDeleteReportSuccess() {        testReport.setStatus(ReportStatusEnum.DRAFT.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenReturn(testReport);

        carbonService.deleteReport(currentUser, 1L);

        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("delete report fails when not draft")
    void testDeleteReportFailNotDraft() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.deleteReport(currentUser, 1L));
        verify(carbonReportRepository, never()).save(any());
    }

    // ==================== Additional coverage tests ====================

    @Test
    @DisplayName("submit report fails when enterprise not found")
    void testSubmitReportFailEnterpriseNotFound() {
        testReport.setStatus(ReportStatusEnum.DRAFT.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.empty());

        assertThrows(CarbonException.class, () -> carbonService.submitReport(currentUser, 1L));
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("submit report fails when no permission (report belongs to different enterprise)")
    void testSubmitReportFailNoPermission() {
        testReport.setStatus(ReportStatusEnum.DRAFT.getCode());
        testReport.setEnterpriseId(999L); // different enterprise
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));

        assertThrows(CarbonException.class, () -> carbonService.submitReport(currentUser, 1L));
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("submit report fails when already submitted")
    void testSubmitReportFailAlreadySubmitted() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));

        assertThrows(CarbonException.class, () -> carbonService.submitReport(currentUser, 1L));
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("review report fails when report not reviewable (DRAFT status)")
    void testReviewReportFailNotReviewable() {
        testReport.setStatus(ReportStatusEnum.DRAFT.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "Approved");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser, reviewRequest));
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("review report fails with invalid review result (null)")
    void testReviewReportFailInvalidResult() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, null, "Comment");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser, reviewRequest));
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("review report fails with invalid review result (not APPROVED or REJECTED)")
    void testReviewReportFailInvalidDecision() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.ON_CHAIN.getCode(), "Comment");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser, reviewRequest));
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("certify report fails with invalid certification decision")
    void testCertifyReportFailInvalidDecision() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "certified");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.certifyReport(currentUser, certificationRequest));
        verify(blockchainService, never()).commitReportSnapshot(any());
    }

    @Test
    @DisplayName("certify report rejects with comment")
    void testCertifyReportRejectWithComment() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setReviewComment("Existing comment");
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.REJECTED.getCode(), "Certification issues found");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.REJECTED.getCode(), response.getStatus());
        verify(blockchainService, never()).commitReportSnapshot(any());
    }

    @Test
    @DisplayName("certify report rejects without existing comment")
    void testCertifyReportRejectWithoutExistingComment() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setReviewComment(null);
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.REJECTED.getCode(), "Issues");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.REJECTED.getCode(), response.getStatus());
    }

    @Test
    @DisplayName("certify report rejects with blank comment")
    void testCertifyReportRejectWithBlankComment() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setReviewComment("");
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.REJECTED.getCode(), "");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.REJECTED.getCode(), response.getStatus());
    }

    @Test
    @DisplayName("certify report with null review comment on rejection")
    void testCertifyReportRejectWithNullComment() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setReviewComment("previous");
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.REJECTED.getCode(), null);

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.REJECTED.getCode(), response.getStatus());
    }

    /**
     * 畸形 emissionData 必须**拒绝创建**，而不是静默落库 totalEmission=0。
     *
     * <p>旧断言曾要求本用例「创建成功并 save」，把「静默归零」这个最危险的旧行为
     * 固化成了契约——真实排放被记成 0 却显示创建成功，后续评级/配额/交易全部失真。
     * 语义变更后该断言必须同步：应抛数据格式异常且不落库。</p>
     */
    @Test
    @DisplayName("create report rejects malformed emission data (no silent zero)")
    void testCreateReportWithMalformedEmissionData() throws Exception {
        reportRequest.setEmissionData("not-json");
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree("not-json")).thenThrow(new RuntimeException("parse error"));

        assertThrows(CarbonException.class,
                () -> carbonService.createReport(currentUser, reportRequest),
                "畸形载荷应抛数据格式异常");
        verify(carbonReportRepository, never()).save(any(CarbonReport.class));
    }

    /**
     * REQ-S1-02 的预期后果，<b>不是回归</b>：null 载荷与 {@code {"scope1":0}} 同等语义。
     *
     * <p>{@code validateAndParse(null)} 返回全 0，于是 {@code scope1=0}——新不变量把
     * 「静默建一份零排放报告」变成「明确拒绝」。这里不可能「补一个 scope1 再断言成功」：
     * null 载荷里根本无处可补，那样写只会得到一个不存在的夹具。</p>
     */
    @Test
    @DisplayName("create report with null emission data is rejected by the scope1 invariant")
    void testCreateReportWithNullEmissionData() {
        reportRequest.setEmissionData(null);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.createReport(currentUser, reportRequest),
                "null 排放数据不再静默建零排放报告");
        assertEquals(ErrorCode.CARBON_DATA_SUBMIT_FAILED, ex.getCode(),
                "必须与 {\"scope1\":0} 同码，实际: " + ex.getMessage());
        verify(carbonReportRepository, never()).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("create report rejects negative activity_data (BUG-03)")
    void testCreateReportRejectsNegativeEmission() throws Exception {
        String emissionJson = "{\"scope1\":[{\"activity_data\":-100,\"emission_factor\":0.5}]}";
        reportRequest.setEmissionData(emissionJson);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(emissionJson))
                .thenReturn(new ObjectMapper().readTree(emissionJson));

        assertThrows(CarbonException.class,
                () -> carbonService.createReport(currentUser, reportRequest));
        verify(carbonReportRepository, never()).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("create report rejects negative scalar emission data (scope1=-100.5, scope2=-50.0)")
    void testCreateReportRejectsNegativeScalarEmissionData() throws Exception {
        String emissionJson = "{\"scope1\": -100.5, \"scope2\": -50.0}";
        reportRequest.setEmissionData(emissionJson);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(emissionJson))
                .thenReturn(new ObjectMapper().readTree(emissionJson));

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.createReport(currentUser, reportRequest));
        assertTrue(ex.getMessage().contains("不能为负数"));
        verify(carbonReportRepository, never()).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("create report rejects negative string emission data (scope1='-100.5')")
    void testCreateReportRejectsNegativeStringEmissionData() throws Exception {
        String emissionJson = "{\"scope1\": \"-100.5\"}";
        reportRequest.setEmissionData(emissionJson);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(emissionJson))
                .thenReturn(new ObjectMapper().readTree(emissionJson));

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.createReport(currentUser, reportRequest));
        assertTrue(ex.getMessage().contains("不能为负数"));
        verify(carbonReportRepository, never()).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("create report rejects negative totalEmission (totalEmission=-500.0)")
    void testCreateReportRejectsNegativeTotalEmission() throws Exception {
        String emissionJson = "{\"totalEmission\": -500.0}";
        reportRequest.setEmissionData(emissionJson);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(emissionJson))
                .thenReturn(new ObjectMapper().readTree(emissionJson));

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.createReport(currentUser, reportRequest));
        assertTrue(ex.getMessage().contains("不能为负数"));
        verify(carbonReportRepository, never()).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("list my reports fails when enterprise not found")
    void testListMyReportsFailEnterpriseNotFound() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.empty());

        assertThrows(CarbonException.class,
                () -> carbonService.listMyReports(currentUser, null, null, null, 1, 10));
    }

    /**
     * 落库路径上的量级门禁（T-15-26 / T-15-27 的服务层证据）。
     *
     * <p>{@code createReport} → {@code parseEmissionTotals} → {@code EmissionDataValidator.validateAndParse}
     * 是表单/JSON 进库的唯一路径。这里构造一份「原煤低位发热量把 GJ/t 当 kJ/kg 填」
     * （20.908 而非 20908）的载荷，断言请求被拒且一条记录都没落库。</p>
     *
     * <p>只断言异常类型是不够的：本计划的交付物之一是「报错可诊断」，
     * 所以消息里的中文参数名与实际值必须一并断言。</p>
     */
    @Test
    @DisplayName("create report rejects out-of-magnitude coal NCV (rawCoalNcv=20.908 填成 GJ/t 口径)")
    void testCreateReportRejectsOutOfMagnitudeCoalNcv() throws Exception {
        // 13-06：载荷补 templateType —— EmissionDataMapper 产出的 nationalStandardInputs 恒带该字段；
        // 缺失它会先被 TemplateType.fromCode 拒绝（T-13-34），测不到量级门禁本身。
        String emissionJson = "{\"scope1\":[],\"nationalStandardInputs\":"
                + "{\"templateType\":\"POWGEN_25\",\"rawCoalNcv\":20.908}}";
        reportRequest.setEmissionData(emissionJson);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(emissionJson))
                .thenReturn(new ObjectMapper().readTree(emissionJson));

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.createReport(currentUser, reportRequest));

        assertTrue(ex.getMessage().contains("原煤低位发热量"),
                "报错须定位到具体参数，实际: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("20.908"),
                "报错须含实际值，实际: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("5000") && ex.getMessage().contains("40000"),
                "报错须给出国标口径窗口，实际: " + ex.getMessage());
        verify(carbonReportRepository, never()).save(any(CarbonReport.class));
    }

    /**
     * 同一门禁的合法侧：合规国标口径载荷必须能正常建单。
     *
     * <p>与上一条成对存在——只测「拒绝」无法区分「校验生效」与「校验把所有人都拒了」。</p>
     */
    @Test
    @DisplayName("create report accepts in-range national standard coal parameters (20908 / 27.84)")
    void testCreateReportAcceptsInRangeNationalStandardInputs() throws Exception {
        String emissionJson = "{\"scope1\":2000,\"nationalStandardInputs\":"
                + "{\"templateType\":\"POWGEN_25\",\"rawCoalNcv\":20908,\"rawCoalCc\":27.84}}";
        reportRequest.setEmissionData(emissionJson);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(emissionJson))
                .thenReturn(new ObjectMapper().readTree(emissionJson));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenReturn(testReport);

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);

        assertNotNull(response);
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));
    }

    /**
     * 量级门禁的<b>覆盖边界契约</b>（REQ-P-08 / D-06）。
     *
     * <p>2026-11-08 的 Phase 15 UAT 在实机填入 {@code rawCoalFc=999999999} 后报告创建成功，
     * 当时被记为缺陷 G-15-7。复核后确认这是<b>已裁定的设计边界</b>，不是漏检：</p>
     *
     * <p>{@code TemplateFieldRegistry} 的窗口表刻意只覆盖十个 {@code Ncv} / {@code Cc} 列，
     * 注释写明「{@code Fc} / 电量 / SF6 的单位错填不会造成 1000× 系统性偏差
     * （且无可靠的国标量级锚点）」。消耗量没有国标量级锚点，任何窄窗口都会误杀真实数据。</p>
     *
     * <p>本用例把这条边界钉死：<b>消耗量越界放行</b>，而同一份载荷里的
     * <b>发热量越界必须被拒</b>。若将来有人给 {@code Fc} 补了窗口，或反过来把
     * {@code Ncv} 的窗口删了，这条会失败并迫使重新裁决 REQ-P-08。</p>
     */
    @Test
    @DisplayName("量级边界契约：消耗量 Fc 越界放行（无国标锚点），同载荷的 Ncv 越界必须被拒")
    void testMagnitudeBoundaryCoversNcvButNotFc() throws Exception {
        // 消耗量 999999999 t 不在窗口表内——按 D-06 刻意放行
        String fcOnly = "{\"scope1\":2000,\"nationalStandardInputs\":"
                + "{\"templateType\":\"POWGEN_25\",\"rawCoalFc\":999999999,\"rawCoalNcv\":20908}}";
        reportRequest.setEmissionData(fcOnly);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(fcOnly)).thenReturn(new ObjectMapper().readTree(fcOnly));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenReturn(testReport);

        CarbonReportResponse accepted = carbonService.createReport(currentUser, reportRequest);
        assertNotNull(accepted, "消耗量越界按已裁定边界放行，不应抛异常");

        // 同一份数据的发热量越界则必须被拒——证明门禁本身在工作，上一条不是「校验整体失效」
        String ncvOutOfRange = "{\"scope1\":[],\"nationalStandardInputs\":"
                + "{\"templateType\":\"POWGEN_25\",\"rawCoalFc\":999999999,\"rawCoalNcv\":20.908}}";
        reportRequest.setEmissionData(ncvOutOfRange);
        when(objectMapper.readTree(ncvOutOfRange))
                .thenReturn(new ObjectMapper().readTree(ncvOutOfRange));

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.createReport(currentUser, reportRequest));
        assertTrue(ex.getMessage().contains("原煤低位发热量"),
                "Ncv 越界仍须被拒并定位到字段，实际: " + ex.getMessage());
    }

    @Test
    @DisplayName("get report with enterprise and reviewer names resolved")
    void testGetReportWithEnterpriseAndReviewer() {
        testReport.setReviewerId(2L);
        User reviewer = User.builder().realName("Reviewer A").build();
        reviewer.setId(2L);

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));
        when(userRepository.findById(2L)).thenReturn(Optional.of(reviewer));

        CarbonReportResponse response = carbonService.getReport(currentUser, 1L);

        assertNotNull(response);
        assertEquals("Test Enterprise", response.getEnterpriseName());
        assertEquals("Reviewer A", response.getReviewerName());
    }

    @Test
    @DisplayName("get report with missing enterprise and reviewer")
    void testGetReportWithMissingEnterpriseAndReviewer() {
        testReport.setReviewerId(999L);
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.empty());
        when(userRepository.findById(999L)).thenReturn(Optional.empty());

        CarbonReportResponse response = carbonService.getReport(currentUser, 1L);

        assertNotNull(response);
    }

    @Test
    @DisplayName("certify report with accounting period longer than 4 chars")
    void testCertifyReportWithLongAccountingPeriod() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setTotalEmission(BigDecimal.TEN);
        testReport.setAccountingPeriod("2024-Q1-detail");
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.ON_CHAIN.getCode(), "certified");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-456");

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.ON_CHAIN.getCode(), response.getStatus());
        verify(emissionRatingService).recalculateYearlyRating(eq(1L), eq("2024"), eq(1L));
    }

    @Test
    @DisplayName("certify report with null accounting period uses current year")
    void testCertifyReportWithNullAccountingPeriod() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setTotalEmission(BigDecimal.TEN);
        testReport.setAccountingPeriod(null);
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.ON_CHAIN.getCode(), "certified");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-789");

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);

        assertNotNull(response);
        verify(emissionRatingService).recalculateYearlyRating(eq(1L), any(), eq(1L));
    }

    @Test
    @DisplayName("certify report with empty accounting period uses current year")
    void testCertifyReportWithEmptyAccountingPeriod() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setTotalEmission(BigDecimal.TEN);
        testReport.setAccountingPeriod("");
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.ON_CHAIN.getCode(), "certified");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-101");

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);

        assertNotNull(response);
        verify(emissionRatingService).recalculateYearlyRating(eq(1L), any(), eq(1L));
    }

    @Test
    @DisplayName("review report with REJECTED status")
    void testReviewReportRejected() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.REJECTED.getCode(), "Needs revision");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.reviewReport(currentUser, reviewRequest);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.REJECTED.getCode(), response.getStatus());
        verify(creditScoreService, times(1)).deductPoints(
                eq(testReport.getEnterpriseId()),
                any(Integer.class),
                any(String.class),
                eq(currentUser.getUserId()),
                eq(testReport.getId()));
    }

    // ==================== Additional branch coverage tests ====================

    @Test
    @DisplayName("isReviewerDecision-当reviewResult为null时返回false")
    void testIsReviewerDecisionNull() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, null, "Comment");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser, reviewRequest));
    }

    @Test
    @DisplayName("isCertificationDecision-当reviewResult为null时返回false")
    void testIsCertificationDecisionNull() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        ReviewRequest certificationRequest = new ReviewRequest(1L, null, "certified");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.certifyReport(currentUser, certificationRequest));
    }

    @Test
    @DisplayName("certifyReport-拒绝时评论非空非blank且无已有评论")
    void testCertifyReportRejectWithNewCommentOnly() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setReviewComment(null);
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.REJECTED.getCode(), "Certification issues");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);
        assertNotNull(response);
        assertEquals(ReportStatusEnum.REJECTED.getCode(), response.getStatus());
    }

    @Test
    @DisplayName("certifyReport-拒绝时评论非空非blank且已有评论")
    void testCertifyReportRejectWithExistingAndNewComment() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setReviewComment("Previous comment");
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.REJECTED.getCode(), "More issues");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);
        assertNotNull(response);
        assertEquals(ReportStatusEnum.REJECTED.getCode(), response.getStatus());
    }

    @Test
    @DisplayName("toResponse-enterpriseId为null时enterpriseName为null")
    void testToResponseNullEnterpriseId() {
        testReport.setEnterpriseId(null);
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        CarbonReportResponse response = carbonService.getReport(currentUser, 1L);
        assertNull(response.getEnterpriseName());
    }

    @Test
    @DisplayName("toResponse-reviewerId为null时reviewerName为null")
    void testToResponseNullReviewerId() {
        testReport.setReviewerId(null);
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));

        CarbonReportResponse response = carbonService.getReport(currentUser, 1L);
        assertNull(response.getReviewerName());
    }

    @Test
    @DisplayName("toResponse-status为null时statusText为null")
    void testToResponseNullStatus() {
        testReport.setStatus(null);
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        CarbonReportResponse response = carbonService.getReport(currentUser, 1L);
        assertNull(response.getStatusText());
    }

    @Test
    @DisplayName("parseEmissionTotals-带完整scope1/2/3数据")
    void testCreateReportWithFullEmissionData() {
        String emissionData = "{\"scope1\":[{\"activity_data\":\"100\",\"emission_factor\":\"2.5\"}],\"scope2\":[{\"activity_data\":\"200\",\"emission_factor\":\"1.5\"}],\"scope3\":[{\"activity_data\":\"50\",\"emission_factor\":\"3.0\"}]}";
        reportRequest.setEmissionData(emissionData);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);
        assertNotNull(response);
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("parseEmissionTotals-仅scope1数据")
    void testCreateReportWithScope1Only() {
        String emissionData = "{\"scope1\":[{\"activity_data\":\"100\",\"emission_factor\":\"2.5\"}]}";
        reportRequest.setEmissionData(emissionData);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);
        assertNotNull(response);
    }

    @Test
    @DisplayName("normalizeFilter-空字符串返回null")
    void testListMyReportsWithEmptyFilters() {
        Page<CarbonReport> page = new PageImpl<>(Arrays.asList(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.searchMyReports(eq(1L), eq(null), isNull(), isNull(), any(Pageable.class))).thenReturn(page);
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));

        Page<CarbonReportResponse> result = carbonService.listMyReports(currentUser, null, "", "  ", 1, 10);
        assertNotNull(result);
    }

    @Test
    @DisplayName("certifyReport-ON_CHAIN时带空accountingPeriod使用当前年")
    void testCertifyReportOnChainWithEmptyAccountingPeriod() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setTotalEmission(BigDecimal.TEN);
        testReport.setAccountingPeriod("");
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.ON_CHAIN.getCode(), "certified");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-202");

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);
        assertNotNull(response);
        assertEquals(ReportStatusEnum.ON_CHAIN.getCode(), response.getStatus());
    }

    @Test
    @DisplayName("deleteReport-报告不存在时抛出异常")
    void testDeleteReportNotFound() {
        when(carbonReportRepository.findByIdAndDeletedFalse(999L)).thenReturn(Optional.empty());

        assertThrows(CarbonException.class, () -> carbonService.deleteReport(currentUser, 999L));
    }

    @Test
    @DisplayName("deleteReport-非草稿状态不能删除")
    void testDeleteReportNotDraftStatus() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.deleteReport(currentUser, 1L));
    }

    @Test
    @DisplayName("submitReport-报告不存在时抛出异常")
    void testSubmitReportNotFound() {
        when(carbonReportRepository.findByIdAndDeletedFalse(999L)).thenReturn(Optional.empty());

        assertThrows(CarbonException.class, () -> carbonService.submitReport(currentUser, 999L));
    }

    @Test
    @DisplayName("listMyReports-企业不存在时抛出异常")
    void testListMyReportsEnterpriseNotFound() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.empty());

        assertThrows(CarbonException.class,
                () -> carbonService.listMyReports(currentUser, null, null, null, 1, 10));
    }

    @Test
    @DisplayName("certifyReport-ON_CHAIN时带4字符accountingPeriod")
    void testCertifyReportOnChainWithFourCharAccountingPeriod() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setTotalEmission(BigDecimal.TEN);
        testReport.setAccountingPeriod("2024");
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.ON_CHAIN.getCode(), "certified");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-303");

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);
        assertNotNull(response);
        verify(emissionRatingService).recalculateYearlyRating(eq(1L), eq("2024"), eq(1L));
    }

    // ==================== Additional branch coverage tests (batch 2) ====================

    @Test
    @DisplayName("submitReport-UNDER_REVIEW状态不可提交")
    void testSubmitReportFailUnderReviewStatus() {
        testReport.setStatus(ReportStatusEnum.UNDER_REVIEW.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));

        assertThrows(CarbonException.class, () -> carbonService.submitReport(currentUser, 1L));
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("submitReport-APPROVED状态不可提交")
    void testSubmitReportFailApprovedStatus() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));

        assertThrows(CarbonException.class, () -> carbonService.submitReport(currentUser, 1L));
    }

    @Test
    @DisplayName("submitReport-ON_CHAIN状态不可提交")
    void testSubmitReportFailOnChainStatus() {
        testReport.setStatus(ReportStatusEnum.ON_CHAIN.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));

        assertThrows(CarbonException.class, () -> carbonService.submitReport(currentUser, 1L));
    }

    @Test
    @DisplayName("submitReport-REJECTED状态可以重新提交")
    void testSubmitReportSuccessRejectedStatus() {
        testReport.setStatus(ReportStatusEnum.REJECTED.getCode());
        testReport.setEmissionData("{\"scope1\":2000,\"scope2\":[],\"scope3\":[]}");
        ObjectMapper realMapper = new ObjectMapper();
        try {
            var mockNode = realMapper.readTree("{\"scope1\":2000,\"scope2\":[],\"scope3\":[]}");
            when(objectMapper.readTree(any(String.class))).thenReturn(mockNode);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenReturn(testReport);
        // D13：被驳回的报告重提时必须重新签名成功（编辑会让旧签名失效）
        when(digitalSignatureService.signReport(any(), any()))
                .thenReturn(com.oaiss.chain.dto.SignatureResult.builder()
                        .signature("re-signed-sig").build());

        CarbonReportResponse response = carbonService.submitReport(currentUser, 1L);
        assertNotNull(response);
        verify(carbonReportRepository).save(any(CarbonReport.class));
        assertEquals("re-signed-sig", testReport.getSignatureData(), "重提必须带上新签名");
    }

    /**
     * D13 安全回归：被驳回的报告若无法重新签名，提交必须被拒绝。
     *
     * <p>这是堵住「编辑一次就能让带签名的报告变成无签名报告并继续走审核上链」的通道：
     * 审核侧对「无签名」返回 null 并放行（存量兼容），所以提交侧必须守住。</p>
     */
    @Test
    @DisplayName("D13安全: 被驳回报告无法重签时拒绝提交（不产出无签名报告）")
    void testSubmitRejectedReportWithoutResignIsBlocked() {
        testReport.setStatus(ReportStatusEnum.REJECTED.getCode());
        // 判定不能用「状态是驳回」，否则会误伤「驳回后原样重提」的无密钥存量企业。
        // 正确判据是：报告里已有一份签名，但它与当前内容对不上（说明被编辑过）。
        testReport.setSignatureData("stale-signature-from-before-edit");
        testReport.setEmissionData("{\"scope1\":2000,\"scope2\":[],\"scope3\":[]}");
        ObjectMapper realMapper = new ObjectMapper();
        try {
            var mockNode = realMapper.readTree("{\"scope1\":2000,\"scope2\":[],\"scope3\":[]}");
            when(objectMapper.readTree(any(String.class))).thenReturn(mockNode);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        // 旧签名验不过 → 签名与内容已不符，必须重签
        when(digitalSignatureService.verifyAgainstKeyHistory(any(), any(), eq("stale-signature-from-before-edit"), any()))
                .thenReturn(noKeyMatch());
        // 重签又因无密钥失败 → 拒绝提交
        when(digitalSignatureService.signReport(any(), any()))
                .thenThrow(new RuntimeException("no usable key pair"));

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.submitReport(currentUser, 1L));
        assertTrue(ex.getMessage().contains("需重新数字签名"),
                "错误信息应引导用户去检查密钥，实际: " + ex.getMessage());
        verify(carbonReportRepository, never()).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("驳回后原样重提（无密钥存量企业）不应被签名闸门拦截")
    void testResubmitRejectedReportWithoutAnySignatureIsAllowed() {
        // 对齐 BusinessScenarioTest.reportRejected_ThenResubmit：
        // 企业从未生成密钥、报告也从未签过名。驳回 ≠ 已编辑，不能要求他先有密钥。
        testReport.setStatus(ReportStatusEnum.REJECTED.getCode());
        testReport.setSignatureData(null);
        testReport.setEmissionData("{\"scope1\":2000,\"scope2\":[],\"scope3\":[]}");
        ObjectMapper realMapper = new ObjectMapper();
        try {
            var mockNode = realMapper.readTree("{\"scope1\":2000,\"scope2\":[],\"scope3\":[]}");
            when(objectMapper.readTree(any(String.class))).thenReturn(mockNode);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(i -> i.getArgument(0));
        when(digitalSignatureService.signReport(any(), any()))
                .thenThrow(new RuntimeException("no usable key pair"));

        CarbonReportResponse response = carbonService.submitReport(currentUser, 1L);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.SUBMITTED.getCode(), response.getStatus());
    }

    // ==================== 空白审核意见拦截（D-22-09 / REQ-S3-04 / T-22-06）====================
    //
    // 三条一起才完整：null 要拒、纯空白要拒、通过也要拒。只测「驳回 + 空串」时，
    // 一个只按 reviewResult 分支的实现会全绿，而直调 API 仍可用空内容「通过」一份报告。

    @Test
    @DisplayName("空白审核意见-通过时 reviewComment 为 null → 拒绝且不写库")
    void testReviewReportRejectsNullCommentOnApprove() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), null);

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.reviewReport(currentUser, reviewRequest));
        assertTrue(ex.getMessage().contains("审核意见不能为空"),
                "必须给出可读原因（前端会原样透出），实际: " + ex.getMessage());
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("空白审核意见-驳回时 reviewComment 纯空白 → 拒绝且不写库")
    void testReviewReportRejectsBlankCommentOnReject() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.REJECTED.getCode(), "   \n\t ");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser, reviewRequest));
        // 驳回会冲正配额、扣企业信誉分——一旦执行就无法当作没发生
        verify(carbonReportRepository, never()).save(any());
        verify(creditScoreService, never()).deductPoints(any(), any(Integer.class), any(String.class), any(), any());
    }

    /**
     * CR-02：全角空格（U+3000）必须同样被拦。
     *
     * <p>中文输入法很容易打出全角空格。{@code String.trim()} 只剥掉 {@code <= ' '} 的字符，
     * **不包含 U+3000**；而前端 JS 的 {@code trim()} 会剥。用 {@code trim()} 就会留下
     * 「界面拦住了、直调 API 却能塞进一串全角空格」的不对称，而 {@code review_comment}
     * 是留痕审计的依据。这条用例在 {@code isBlank()} 下通过、在 {@code trim().isEmpty()} 下必红。</p>
     */
    @Test
    @DisplayName("空白审核意见-全角空格 U+3000 → 必须拒绝（trim() 抓不到，isBlank() 才能）")
    void testReviewReportRejectsIdeographicSpaceComment() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        // 三个全角空格
        ReviewRequest reviewRequest =
                new ReviewRequest(1L, ReportStatusEnum.REJECTED.getCode(), "\u3000\u3000\u3000");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser, reviewRequest),
                "全角空格不是「有理由的审核意见」；放行等于让审计留痕表收到一行视觉空白的记录");
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("空白审核意见-通过时 reviewComment 空串 → 拒绝（通过/驳回一视同仁）")
    void testReviewReportRejectsEmptyCommentOnApprove() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser, reviewRequest));
        verify(carbonReportRepository, never()).save(any());
        // 拒绝必须发生在验签与上链之前：链上写入不可回滚
        verify(blockchainService, never()).commitReportSnapshot(any());
    }

    @Test
    @DisplayName("空白审核意见-非法决定优先于空意见报错（决定非法不应被「意见为空」掩盖）")
    void testReviewReportInvalidDecisionReportedBeforeBlankComment() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, 99, null);

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.reviewReport(currentUser, reviewRequest));
        assertFalse(ex.getMessage().contains("审核意见不能为空"),
                "决定非法应报「决定非法」——顺序反了会让排查方向完全错，实际: " + ex.getMessage());
    }

    @Test
    @DisplayName("reviewReport-UNDER_REVIEW状态可审核并自动上链")
    void testReviewReportSuccessUnderReviewStatus() {
        testReport.setStatus(ReportStatusEnum.UNDER_REVIEW.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "Good");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-under-review");

        CarbonReportResponse response = carbonService.reviewReport(currentUser, reviewRequest);
        assertNotNull(response);
        assertEquals(ReportStatusEnum.ON_CHAIN.getCode(), response.getStatus());
        assertEquals("tx-under-review", response.getBlockchainTxHash());
    }

    @Test
    @DisplayName("reviewReport-APPROVED状态不可审核")
    void testReviewReportFailApprovedStatus() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "Good");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser, reviewRequest));
    }

    @Test
    @DisplayName("reviewReport-ON_CHAIN状态不可审核")
    void testReviewReportFailOnChainStatus() {
        testReport.setStatus(ReportStatusEnum.ON_CHAIN.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "Good");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser, reviewRequest));
    }

    @Test
    @DisplayName("deleteReport-REJECTED状态不可删除")
    void testDeleteReportFailRejectedStatus() {
        testReport.setStatus(ReportStatusEnum.REJECTED.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.deleteReport(currentUser, 1L));
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("deleteReport-UNDER_REVIEW状态不可删除")
    void testDeleteReportFailUnderReviewStatus() {
        testReport.setStatus(ReportStatusEnum.UNDER_REVIEW.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.deleteReport(currentUser, 1L));
    }

    @Test
    @DisplayName("createReport-仅scope2数据")
    void testCreateReportWithScope2Only() {
        String emissionData = "{\"scope1\":2000,\"scope2\":[{\"activity_data\":\"200\",\"emission_factor\":\"1.5\"}]}";
        reportRequest.setEmissionData(emissionData);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);
        assertNotNull(response);
    }

    @Test
    @DisplayName("createReport-仅scope3数据")
    void testCreateReportWithScope3Only() {
        String emissionData = "{\"scope1\":2000,\"scope3\":[{\"activity_data\":\"50\",\"emission_factor\":\"3.0\"}]}";
        reportRequest.setEmissionData(emissionData);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);
        assertNotNull(response);
    }

    @Test
    @DisplayName("createReport-scope2+scope3数据")
    void testCreateReportWithScope2And3() {
        String emissionData = "{\"scope1\":2000,\"scope2\":[{\"activity_data\":\"200\",\"emission_factor\":\"1.5\"}],\"scope3\":[{\"activity_data\":\"50\",\"emission_factor\":\"3.0\"}]}";
        reportRequest.setEmissionData(emissionData);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);
        assertNotNull(response);
    }

    @Test
    @DisplayName("createReport-空scope数组数据")
    void testCreateReportWithEmptyScopeArrays() {
        String emissionData = "{\"scope1\":2000,\"scope2\":[],\"scope3\":[]}";
        reportRequest.setEmissionData(emissionData);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);
        assertNotNull(response);
    }

    @Test
    @DisplayName("listReports-带企业ID和状态筛选")
    void testListReportsWithFilters() {
        Page<CarbonReport> page = new PageImpl<>(Arrays.asList(testReport));
        when(carbonReportRepository.search(eq(1L), eq(0), eq("test"), any(Pageable.class))).thenReturn(page);

        Page<CarbonReportResponse> result = carbonService.listReports(1L, 0, "test", 1, 10);
        assertNotNull(result);
        assertEquals(1, result.getContent().size());
    }

    @Test
    @DisplayName("listReports-普通企业用户越权调用抛出权限拒绝异常")
    void testListReportsThrowsForEnterpriseUser() {
        JwtUserDetails entUser = JwtUserDetails.builder()
                .userId(1L)
                .username("enterprise001")
                .roles(List.of("ENTERPRISE"))
                .build();

        BusinessException exception = assertThrows(BusinessException.class,
                () -> carbonService.listReports(entUser, null, null, null, 1, 10));
        assertEquals(ErrorCode.PERMISSION_DENIED, exception.getCode());
    }

    @Test
    @DisplayName("reviewReport-报告不存在时抛出异常")
    void testReviewReportNotFound() {
        when(carbonReportRepository.findByIdAndDeletedFalse(999L)).thenReturn(Optional.empty());
        ReviewRequest reviewRequest = new ReviewRequest(999L, ReportStatusEnum.APPROVED.getCode(), "Good");

        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser, reviewRequest));
    }

    @Test
    @DisplayName("certifyReport-报告不存在时抛出异常")
    void testCertifyReportNotFound() {
        when(carbonReportRepository.findByIdAndDeletedFalse(999L)).thenReturn(Optional.empty());
        ReviewRequest certificationRequest = new ReviewRequest(999L, ReportStatusEnum.ON_CHAIN.getCode(), "certified");

        assertThrows(CarbonException.class, () -> carbonService.certifyReport(currentUser, certificationRequest));
    }

    @Test
    @DisplayName("certifyReport-ON_CHAIN但accountingPeriod为null")
    void testCertifyReportOnChainWithNullAccountingPeriod() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setTotalEmission(BigDecimal.TEN);
        testReport.setAccountingPeriod(null);
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.ON_CHAIN.getCode(), "certified");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-null-period");

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);
        assertNotNull(response);
        assertEquals(ReportStatusEnum.ON_CHAIN.getCode(), response.getStatus());
        // null accountingPeriod → uses current year
        verify(emissionRatingService).recalculateYearlyRating(eq(1L), any(), eq(1L));
    }

    @Test
    @DisplayName("certifyReport-ON_CHAIN但accountingPeriod为空字符串")
    void testCertifyReportOnChainWithEmptyAccountingPeriodV2() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setTotalEmission(BigDecimal.TEN);
        testReport.setAccountingPeriod("");
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.ON_CHAIN.getCode(), "certified");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-empty-period");

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);
        assertNotNull(response);
        verify(emissionRatingService).recalculateYearlyRating(eq(1L), any(), eq(1L));
    }

    @Test
    @DisplayName("certifyReport-拒绝时不修改blockchainTxHash")
    void testCertifyReportRejectClearsBlockchainHash() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setBlockchainTxHash("old-hash");
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.REJECTED.getCode(), "Issues");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);
        assertNotNull(response);
        assertNull(response.getBlockchainTxHash());
        assertNull(response.getOnChainAt());
    }

    @Test
    @DisplayName("getReport-状态为ON_CHAIN时statusText正确")
    void testGetReportOnChainStatus() {
        testReport.setStatus(ReportStatusEnum.ON_CHAIN.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));

        CarbonReportResponse response = carbonService.getReport(currentUser, 1L);
        assertNotNull(response);
        assertEquals("已上链", response.getStatusText());
    }

    @Test
    @DisplayName("isReviewerDecision-ON_CHAIN不是有效审核决定")
    void testReviewReportFailOnChainAsDecision() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.ON_CHAIN.getCode(), "on chain");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.reviewReport(currentUser, reviewRequest));
    }

    @Test
    @DisplayName("isCertificationDecision-APPROVED不是有效认证决定")
    void testCertifyReportFailApprovedAsDecision() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "approved");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));

        assertThrows(CarbonException.class, () -> carbonService.certifyReport(currentUser, certificationRequest));
    }

    // ==================== Branch coverage: parseEmissionTotals with mocked objectMapper ====================

    @Test
    @DisplayName("parseEmissionTotals-仅scope1有数据(mock objectMapper),覆盖scope2/scope3缺失分支")
    void testCreateReportScope1OnlyWithParsedData() throws Exception {
        String emissionData = "{\"scope1\":[{\"activity_data\":\"100\",\"emission_factor\":\"2.5\"}]}";
        reportRequest.setEmissionData(emissionData);

        ObjectMapper realMapper = new ObjectMapper();
        var mockNode = realMapper.readTree(emissionData);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(emissionData)).thenReturn(mockNode);
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);
        assertNotNull(response);
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("parseEmissionTotals-仅scope2有数据(mock objectMapper),覆盖scope1/scope3缺失分支和scope2循环体")
    void testCreateReportScope2OnlyWithParsedData() throws Exception {
        String emissionData = "{\"scope1\":2000,\"scope2\":[{\"activity_data\":\"200\",\"emission_factor\":\"1.5\"}]}";
        reportRequest.setEmissionData(emissionData);

        ObjectMapper realMapper = new ObjectMapper();
        var mockNode = realMapper.readTree(emissionData);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(emissionData)).thenReturn(mockNode);
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);
        assertNotNull(response);
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("parseEmissionTotals-仅scope3有数据(mock objectMapper),覆盖scope3循环体执行")
    void testCreateReportScope3OnlyWithParsedData() throws Exception {
        String emissionData = "{\"scope1\":2000,\"scope3\":[{\"activity_data\":\"50\",\"emission_factor\":\"3.0\"}]}";
        reportRequest.setEmissionData(emissionData);

        ObjectMapper realMapper = new ObjectMapper();
        var mockNode = realMapper.readTree(emissionData);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(emissionData)).thenReturn(mockNode);
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);
        assertNotNull(response);
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("parseEmissionTotals-全部scope有非空数据(mock objectMapper),覆盖所有scope循环体执行")
    void testCreateReportAllScopesWithParsedData() throws Exception {
        String emissionData = "{\"scope1\":[{\"activity_data\":\"100\",\"emission_factor\":\"2.5\"}],"
                + "\"scope2\":[{\"activity_data\":\"200\",\"emission_factor\":\"1.5\"}],"
                + "\"scope3\":[{\"activity_data\":\"50\",\"emission_factor\":\"3.0\"}]}";
        reportRequest.setEmissionData(emissionData);

        ObjectMapper realMapper = new ObjectMapper();
        var mockNode = realMapper.readTree(emissionData);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(objectMapper.readTree(emissionData)).thenReturn(mockNode);
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);
        assertNotNull(response);
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));
    }

    // ==================== Branch coverage: mergeCertificationComment isBlank true branch ====================

    @Test
    @DisplayName("certifyReport-拒绝时已有评论为空白字符串(非null),覆盖mergeCertificationComment的isBlank分支")
    void testCertifyReportRejectWithBlankExistingComment() {
        testReport.setStatus(ReportStatusEnum.APPROVED.getCode());
        testReport.setReviewComment("   "); // blank but not null
        ReviewRequest certificationRequest = new ReviewRequest(1L, ReportStatusEnum.REJECTED.getCode(), "Certification issues");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));

        CarbonReportResponse response = carbonService.certifyReport(currentUser, certificationRequest);
        assertNotNull(response);
        assertEquals(ReportStatusEnum.REJECTED.getCode(), response.getStatus());
        verify(blockchainService, never()).commitReportSnapshot(any());
    }


    /**
     * D15：上链快照必须携带企业归属。
     *
     * <p>v1 只传 emissionData 原文，链码的 EnterpriseID 字段从未赋值，
     * 链上无法回答「这份报告属于哪家企业」——存证因此不能独立验证主体。
     * 此用例用 ArgumentCaptor 抓住真实提交的快照，逐字段核对。</p>
     */
    @Test
    @DisplayName("D15: 上链快照携带企业ID/周期/总量/三范围/签名")
    void testChainSnapshotCarriesOwnershipAndTotals() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        testReport.setEnterpriseId(42L);
        testReport.setAccountingPeriod("2026-Q2");
        testReport.setTotalEmission(new BigDecimal("1234.5678"));
        testReport.setScope1Emission(new BigDecimal("1000.0000"));
        testReport.setScope2Emission(new BigDecimal("234.5678"));
        testReport.setScope3Emission(BigDecimal.ZERO);
        testReport.setSignatureData("sig-abc");
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "Approved");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(i -> i.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-v2-1");
        // 本用例只关心快照内容，验签由其它用例覆盖
        when(digitalSignatureService.verifyAgainstKeyHistory(any(), any(), any(), any())).thenReturn(matched());

        carbonService.reviewReport(currentUser, reviewRequest);

        org.mockito.ArgumentCaptor<CarbonReportSnapshot> captor =
                org.mockito.ArgumentCaptor.forClass(CarbonReportSnapshot.class);
        verify(blockchainService, times(1)).commitReportSnapshot(captor.capture());
        CarbonReportSnapshot snap = captor.getValue();

        assertEquals(Long.valueOf(42L), snap.getEnterpriseId(), "快照必须带企业ID（v1 缺失的核心字段）");
        assertEquals("2026-Q2", snap.getAccountingPeriod());
        assertEquals("1234.5678", snap.getTotalEmission());
        assertEquals("1000.0000", snap.getScope1Emission());
        assertEquals("234.5678", snap.getScope2Emission());
        assertEquals("0", snap.getScope3Emission());
        assertEquals("sig-abc", snap.getSignature(), "快照必须带签名，链上才能独立验证内容未被改");
        assertNotNull(snap.getData(), "快照必须带 emissionData 原文明细");
    }

    // ==================== 沿用上期参数（REQ-P-04 / REQ-P-05） ====================

    /** 一份「含完整国家参数」的历史报告：5 煤种 × (Cc,Ncv) + 脱硫 2 + 电网 1 */
    private static final String PRIOR_FULL_INPUTS = "{\"nationalStandardInputs\":{"
            + "\"templateType\":\"POWGEN_25\","
            + "\"rawCoalCc\":27.84,\"rawCoalNcv\":20908,"
            + "\"cleanedCoalCc\":25.1,\"cleanedCoalNcv\":26000,"
            + "\"otherWashedCoalCc\":24.5,\"otherWashedCoalNcv\":18000,"
            + "\"briquetteCc\":23.9,\"briquetteNcv\":17000,"
            + "\"otherCoalCc\":22.8,\"otherCoalNcv\":15000,"
            + "\"desulfEmissionFactor\":0.5,\"desulfConversionRate\":0.9,"
            + "\"gridEmissionFactor\":0.5703,"
            // 下面这些「消耗量」类键必须永远不出现在返回体，即便历史数据里有
            + "\"rawCoalFc\":1000,\"purchasedElectricity\":500,\"outputQuantity\":60000"
            + "}}";

    /** 组装一份历史报告（只设沿用查询真正读到的字段） */
    private CarbonReport priorReport(Long id, Integer year, Integer quarter, Integer status,
                                    String reportNo, String emissionData) {
        CarbonReport report = CarbonReport.builder()
                .reportNo(reportNo)
                .enterpriseId(1L)
                .submitterId(7L)
                .accountingPeriod(quarter == null ? String.valueOf(year) : year + "-Q" + quarter)
                .title("上期报告")
                .reportType(1)
                .emissionData(emissionData)
                .status(status)
                .periodYear(year)
                .periodQuarter(quarter)
                .build();
        // Lombok 的 @Builder 不继承父类字段，id 必须显式 set（否则 priorReportId 恒为 null）
        report.setId(id);
        return report;
    }

    /** 让 objectMapper.readTree 对这批 payload 返回真实的 Jackson 节点（被测代码要读 JSON） */
    private void useRealObjectMapperFor(String... payloads) {
        ObjectMapper real = new ObjectMapper();
        for (String payload : payloads) {
            try {
                when(objectMapper.readTree(payload)).thenReturn(real.readTree(payload));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Test
    @DisplayName("沿用上期-找到候选时返回完整来源四要素与模板类型")
    void testGetPriorPeriodParamsFound() {
        CarbonReport prior = priorReport(88L, 2025, 4, ReportStatusEnum.APPROVED.getCode(),
                "CR2025Q4001", PRIOR_FULL_INPUTS);
        prior.setUpdatedAt(LocalDateTime.of(2026, 1, 5, 10, 30));
        User submitter = new User();
        submitter.setRealName("张三");

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(eq(1L), eq(2026), eq(1), eq(4), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(eq(1L), eq(2026), eq(1), eq(4), any(Pageable.class)))
                .thenReturn(List.of(prior));
        when(userRepository.findById(7L)).thenReturn(Optional.of(submitter));
        useRealObjectMapperFor(PRIOR_FULL_INPUTS);

        PriorPeriodParamsResponse res =
                carbonService.getPriorPeriodParams(currentUser, null, 2026, 1);

        assertTrue(res.getFound());
        assertNull(res.getReason());
        assertEquals(Long.valueOf(88L), res.getPriorReportId());
        assertEquals("CR2025Q4001", res.getPriorReportNo());
        assertEquals(Integer.valueOf(2025), res.getPeriodYear());
        assertEquals(Integer.valueOf(4), res.getPeriodQuarter());
        assertEquals(Integer.valueOf(ReportStatusEnum.APPROVED.getCode()), res.getStatus());
        assertEquals("审核通过", res.getStatusText());
        assertEquals(LocalDateTime.of(2026, 1, 5, 10, 30), res.getUpdatedAt());
        assertEquals("张三", res.getSubmitterName());
        assertEquals("POWGEN_25", res.getTemplateType());
        assertTrue(res.getSkippedRejectedPeriods().isEmpty());
    }

    @Test
    @DisplayName("沿用上期-键集逐字等于 13 个稳定键，且不含任何消耗量/电量/发电量键")
    void testGetPriorPeriodParamsKeySetIsStableOnly() {
        CarbonReport prior = priorReport(88L, 2025, 4, ReportStatusEnum.APPROVED.getCode(),
                "CR2025Q4001", PRIOR_FULL_INPUTS);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of(prior));
        useRealObjectMapperFor(PRIOR_FULL_INPUTS);

        PriorPeriodParamsResponse res = carbonService.getPriorPeriodParams(currentUser, null, 2026, 1);

        // 13 键逐字锁定：多一个或少一个都失败
        assertEquals(
                List.of(
                        "rawCoalCarbonPercent", "rawCoalNcvKjPerKg",
                        "cleanedCoalCarbonPercent", "cleanedCoalNcvKjPerKg",
                        "otherWashedCoalCarbonPercent", "otherWashedCoalNcvKjPerKg",
                        "briquetteCarbonPercent", "briquetteNcvKjPerKg",
                        "otherCoalCarbonPercent", "otherCoalNcvKjPerKg",
                        "desulfEmissionFactor", "desulfConversionRate", "gridEmissionFactor"),
                List.copyOf(res.getParams().keySet()));

        // 消耗量/电量/发电量物理上不在返回体里（T-15-03）
        for (String key : res.getParams().keySet()) {
            assertFalse(key.endsWith("Fc"), "不得出现消耗量键: " + key);
        }
        assertFalse(res.getParams().containsKey("purchasedElectricity"));
        assertFalse(res.getParams().containsKey("outputQuantity"));
        // 不得出现与持久化口径碰撞的裸 Cc / Ncv 键
        for (String key : res.getParams().keySet()) {
            assertFalse(key.endsWith("Cc"), "不得出现裸 *Cc 键: " + key);
            assertFalse(key.endsWith("Ncv"), "不得出现裸 *Ncv 键: " + key);
        }
    }

    @Test
    @DisplayName("沿用上期-反算的含碳量百分比与 gbTable1.deriveCarbonContent 互逆（±0.01）")
    void testGetPriorPeriodParamsCarbonPercentRoundTrips() {
        CarbonReport prior = priorReport(88L, 2025, 4, ReportStatusEnum.APPROVED.getCode(),
                "CR2025Q4001", PRIOR_FULL_INPUTS);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of(prior));
        useRealObjectMapperFor(PRIOR_FULL_INPUTS);

        PriorPeriodParamsResponse res = carbonService.getPriorPeriodParams(currentUser, null, 2026, 1);

        // 前端正算：CC = C% × 1e6 / NCV / 100；后端反算：C% = CC × NCV / 10000
        // CC=27.84, NCV=20908 → 27.84 × 20908 / 10000 = 58.2084… → 58.21
        assertEquals(0, new BigDecimal("58.21").compareTo(res.getParams().get("rawCoalCarbonPercent")),
                "反算值必须是 58.21");
        // 用前端正算公式复核，必须落在 ±0.01 内（互逆）
        BigDecimal back = res.getParams().get("rawCoalCarbonPercent")
                .multiply(BigDecimal.valueOf(1_000_000))
                .divide(BigDecimal.valueOf(20908), 6, java.math.RoundingMode.HALF_UP)
                .divide(BigDecimal.valueOf(100), 6, java.math.RoundingMode.HALF_UP);
        assertTrue(back.subtract(new BigDecimal("27.84")).abs().compareTo(new BigDecimal("0.01")) <= 0,
                "正算回 CC 必须落在 ±0.01 内，实际 " + back);
        // 反算键全部登记进 derivedKeys（5 个煤种）
        assertEquals(5, res.getDerivedKeys().size());
        assertTrue(res.getDerivedKeys().contains("rawCoalCarbonPercent"));
    }

    @Test
    @DisplayName("沿用上期-最近一期缺国家参数时继续向前回溯")
    void testGetPriorPeriodParamsSkipsCandidateWithoutInputs() {
        CarbonReport noInputs = priorReport(90L, 2025, 4, ReportStatusEnum.APPROVED.getCode(),
                "CR2025Q4002", "{\"scope1\":[]}");
        CarbonReport withInputs = priorReport(89L, 2025, 3, ReportStatusEnum.APPROVED.getCode(),
                "CR2025Q3001", PRIOR_FULL_INPUTS);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of(noInputs, withInputs));
        useRealObjectMapperFor("{\"scope1\":[]}", PRIOR_FULL_INPUTS);

        PriorPeriodParamsResponse res = carbonService.getPriorPeriodParams(currentUser, null, 2026, 1);

        assertTrue(res.getFound());
        assertEquals(Long.valueOf(89L), res.getPriorReportId(), "必须回溯到含国家参数的那一期");
        assertEquals(Integer.valueOf(3), res.getPeriodQuarter());
    }

    @Test
    @DisplayName("沿用上期-全部候选缺国家参数时 found=false 且原因为「无可用上期参数」")
    void testGetPriorPeriodParamsNoUsableParams() {
        CarbonReport noInputs = priorReport(90L, 2025, 4, ReportStatusEnum.APPROVED.getCode(),
                "CR2025Q4002", "{\"scope1\":[]}");

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of(noInputs));
        useRealObjectMapperFor("{\"scope1\":[]}");

        PriorPeriodParamsResponse res = carbonService.getPriorPeriodParams(currentUser, null, 2026, 1);

        assertFalse(res.getFound());
        assertEquals("无可用上期参数", res.getReason());
        assertTrue(res.getParams().isEmpty(), "未找到时 params 必须为空 map，不得有兜底值");
    }

    /**
     * 两数报告载荷：只有两个数 + 因子出处三要素，<b>没有 {@code templateType}</b>。
     *
     * <p>这个形状来自 {@code TwoNumberPayloadRoundTripTest.TWO_NUMBER_EMISSION_DATA}，
     * 是生产环境两数报告落库后的真实形态。关键点在于它<b>带着</b>
     * {@code gridEmissionFactor}——旧实现正是靠这一个键「提取成功」并返回 found=true，
     * 前端因此展示一个 25 项里只有 1 项有值的参数集。
     */
    private static final String TWO_NUMBER_PRIOR_INPUTS =
            "{\"scope1\":2000,\"scope2\":24000,"
                    + "\"nationalStandardInputs\":{"
                    + "\"gridEmissionFactor\":0.5703,"
                    + "\"gridFactorYear\":2022,"
                    + "\"gridFactorSource\":\"生态环境部 2023-02-04 通知（环办气候函）\""
                    + "}}";

    /**
     * REQ-S5-03 / T-21-08：候选报告是两数报告时，返回到专用原因码并保持 found=false。
     *
     * <p><b>它防的是什么：</b>旧实现把两数报告里孤零零的 {@code gridEmissionFactor}
     * 当作「有可用上期参数」，返回 {@code found=true} + 只有电网因子的参数集。
     * 用户看到「已沿用上期参数」就以为 25 项都填好了，实际提交的是一份几乎全空的报告——
     * 这比明确说「没有可沿用的」危险得多，因为它把「没有」伪装成了「有」。</p>
     *
     * <p>三条断言缺一不可：{@code found=false}（不许冒充成功）、原因码精确等于常量
     * （不能退回泛化的「无可用上期参数」，否则用户不知道该走两数口径）、
     * {@code params} 为空 Map（不许带出那个孤零零的因子）。</p>
     */
    @Test
    @DisplayName("REQ-S5-03: 候选报告为两数报告时，沿用上期返回 found=false 与 PRIOR_REASON_TWO_NUMBER")
    void getPriorPeriodParams_twoNumberCandidate_returnsDedicatedReason() {
        CarbonReport twoNumber = priorReport(96L, 2025, 4, ReportStatusEnum.APPROVED.getCode(),
                "CR2025Q4096", TWO_NUMBER_PRIOR_INPUTS);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of(twoNumber));
        useRealObjectMapperFor(TWO_NUMBER_PRIOR_INPUTS);

        PriorPeriodParamsResponse res = carbonService.getPriorPeriodParams(currentUser, null, 2026, 1);

        assertFalse(res.getFound(), "两数报告没有国标参数可沿用，绝不能返回 found=true");
        assertEquals(CarbonService.PRIOR_REASON_TWO_NUMBER, res.getReason(),
                "原因码必须精确等于专用常量，实际: " + res.getReason());
        assertTrue(res.getParams().isEmpty(),
                "不得把单独的 gridEmissionFactor 包装成「成功沿用的参数集」，实际: " + res.getParams());
    }

    /**
     * REQ-S5-03：最近一期是两数报告、更早一期是国标 25 参报告时，必须穿透回溯。
     *
     * <p><b>为什么这条与上一条成对：</b>只有「返回专用原因码」一条时，把循环改成
     * 「碰到两数报告立刻 break」也能全绿——但那样会让一份 2025-Q4 的真实国标报告
     * 因为 2026-Q1 用了两数口径而变得不可沿用，企业被迫重填 25 项。
     * 两数报告只是「这一期不适用」，不构成回溯终点。</p>
     */
    @Test
    @DisplayName("REQ-S5-03: 最近一期为两数报告但更早一期为国标报告时，成功向前回溯并沿用国标参数")
    void getPriorPeriodParams_twoNumberFollowedByHistorical25Param_backtracksToHistorical() {
        // 顺序即优先级：candidates 由仓储按期间倒序返回，最近一期在前
        CarbonReport twoNumber = priorReport(97L, 2026, 1, ReportStatusEnum.APPROVED.getCode(),
                "CR2026Q1097", TWO_NUMBER_PRIOR_INPUTS);
        CarbonReport historical = priorReport(98L, 2025, 4, ReportStatusEnum.APPROVED.getCode(),
                "CR2025Q4098", PRIOR_FULL_INPUTS);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of(twoNumber, historical));
        useRealObjectMapperFor(TWO_NUMBER_PRIOR_INPUTS, PRIOR_FULL_INPUTS);

        PriorPeriodParamsResponse res = carbonService.getPriorPeriodParams(currentUser, null, 2026, 2);

        assertTrue(res.getFound(), "更早期有国标 25 参报告，必须回溯成功");
        assertEquals(Long.valueOf(98L), res.getPriorReportId(),
                "必须取更早的那份国标报告，而不是停在两数报告上");
        assertEquals("POWGEN_25", res.getTemplateType());
        assertEquals(13, res.getParams().size(),
                "回溯到的应是完整 13 个稳定键，实际: " + res.getParams().keySet());
        assertTrue(res.getParams().containsKey("rawCoalNcvKjPerKg"),
                "国标煤质参数必须被提取，实际: " + res.getParams().keySet());
    }

    @Test
    @DisplayName("沿用上期-该企业无任何历史报告时 found=false 且原因为「无上期报告」，不抛异常")
    void testGetPriorPeriodParamsNoHistory() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());

        PriorPeriodParamsResponse res = carbonService.getPriorPeriodParams(currentUser, null, 2026, 1);

        assertFalse(res.getFound());
        assertEquals("无上期报告", res.getReason());
        assertTrue(res.getParams().isEmpty());
        assertTrue(res.getSkippedRejectedPeriods().isEmpty());
    }

    @Test
    @DisplayName("沿用上期-最近一期被驳回而更早一期通过：取更早那期并明示跳过")
    void testGetPriorPeriodParamsSkipsRejectedAndUsesEarlier() {
        CarbonReport rejected = priorReport(95L, 2025, 4, ReportStatusEnum.REJECTED.getCode(),
                "CR2025Q4009", PRIOR_FULL_INPUTS);
        CarbonReport approved = priorReport(94L, 2025, 3, ReportStatusEnum.APPROVED.getCode(),
                "CR2025Q3009", PRIOR_FULL_INPUTS);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(eq(1L), eq(2026), eq(1),
                eq(ReportStatusEnum.REJECTED.getCode()), any(Pageable.class)))
                .thenReturn(List.of(rejected));
        when(carbonReportRepository.findPriorPeriodCandidates(eq(1L), eq(2026), eq(1),
                eq(ReportStatusEnum.REJECTED.getCode()), any(Pageable.class)))
                .thenReturn(List.of(approved));
        useRealObjectMapperFor(PRIOR_FULL_INPUTS);

        PriorPeriodParamsResponse res = carbonService.getPriorPeriodParams(currentUser, null, 2026, 1);

        assertTrue(res.getFound());
        assertEquals(Long.valueOf(94L), res.getPriorReportId(), "必须取更早的已通过期次");
        assertEquals(List.of("2025-Q4"), res.getSkippedRejectedPeriods(),
                "被跳过的期次必须明示，不能无声发生");
    }

    @Test
    @DisplayName("沿用上期-只有被驳回报告时 found=false、原因为被驳回、params 为空")
    void testGetPriorPeriodParamsOnlyRejected() {
        CarbonReport rejected = priorReport(95L, 2025, 4, ReportStatusEnum.REJECTED.getCode(),
                "CR2025Q4009", PRIOR_FULL_INPUTS);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of(rejected));
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());

        PriorPeriodParamsResponse res = carbonService.getPriorPeriodParams(currentUser, null, 2026, 1);

        assertFalse(res.getFound());
        assertEquals("上期报告被驳回，无可用参数", res.getReason());
        assertTrue(res.getParams().isEmpty(), "绝不静默沿用被驳回参数");
        assertEquals(List.of("2025-Q4"), res.getSkippedRejectedPeriods());
    }

    @Test
    @DisplayName("沿用上期-仓库排除条件取自 ReportStatusEnum.REJECTED.getCode()，不是字面量 4")
    void testGetPriorPeriodParamsExclusionUsesEnumCode() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());

        carbonService.getPriorPeriodParams(currentUser, null, 2026, 1);

        org.mockito.ArgumentCaptor<Integer> excluded =
                org.mockito.ArgumentCaptor.forClass(Integer.class);
        verify(carbonReportRepository).findPriorPeriodCandidates(
                anyLong(), anyInt(), any(), excluded.capture(), any(Pageable.class));
        assertEquals(ReportStatusEnum.REJECTED.getCode(), excluded.getValue());
        assertEquals(Integer.valueOf(4), excluded.getValue(), "枚举值当前应为 4");
    }

    @Test
    @DisplayName("沿用上期-企业角色忽略传入的 enterpriseId（结构性防线从「签名无 ID」升级为「有 ID 但不读」）")
    void testGetPriorPeriodParamsUsesDerivedEnterpriseId() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());

        // setUp 构造的 currentUser 没有 roles（null），走「非 ADMIN/REVIEWER」分支，
        // 正是企业角色（及无角色主体）的真实形态
        PriorPeriodParamsResponse withFirst = carbonService.getPriorPeriodParams(currentUser, 1L, 2026, 1);
        PriorPeriodParamsResponse withOther = carbonService.getPriorPeriodParams(currentUser, 999L, 2026, 1);

        // 等价性质：两个不同的 enterpriseId 产出的返回体逐字段一致
        assertEquals(withFirst.getFound(), withOther.getFound());
        assertEquals(withFirst.getReason(), withOther.getReason());
        assertEquals(withFirst.getPriorReportId(), withOther.getPriorReportId());
        assertEquals(withFirst.getParams(), withOther.getParams());
        assertEquals(withFirst.getDerivedKeys(), withOther.getDerivedKeys());
        assertEquals(withFirst.getSkippedRejectedPeriods(), withOther.getSkippedRejectedPeriods());

        // 且企业表从未按传入 ID 查询过——跨租户读取在服务层结构性地不可能
        verify(enterpriseRepository, never()).findById(anyLong());
        verify(enterpriseRepository, times(2)).findByUserId(1L);

        org.mockito.ArgumentCaptor<Long> enterpriseId = org.mockito.ArgumentCaptor.forClass(Long.class);
        verify(carbonReportRepository, times(2)).findPriorPeriodCandidates(
                enterpriseId.capture(), anyInt(), any(), anyInt(), any(Pageable.class));
        for (Long captured : enterpriseId.getAllValues()) {
            assertEquals(testEnterprise.getId(), captured,
                    "企业 ID 必须始终等于 findByUserId 派生出的企业 ID");
        }
    }

    @Test
    @DisplayName("沿用上期-审核员显式指定 enterpriseId 时按该企业查询，不走凭据派生")
    void testGetPriorPeriodParamsReviewerUsesExplicitEnterpriseId() {
        Enterprise other = Enterprise.builder().userId(2L).enterpriseName("Other Enterprise").build();
        other.setId(42L);

        currentUser.setRoles(List.of("REVIEWER"));
        when(enterpriseRepository.findById(42L)).thenReturn(Optional.of(other));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());

        carbonService.getPriorPeriodParams(currentUser, 42L, 2026, 1);

        verify(enterpriseRepository).findById(42L);
        verify(enterpriseRepository, never()).findByUserId(anyLong());
        verify(carbonReportRepository).findPriorPeriodCandidates(
                eq(42L), anyInt(), any(), anyInt(), any(Pageable.class));
    }

    @Test
    @DisplayName("沿用上期-审核员未指定 enterpriseId 时抛业务异常（不静默回落到自己的企业）")
    void testGetPriorPeriodParamsReviewerWithoutEnterpriseId_throws() {
        currentUser.setRoles(List.of("REVIEWER"));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> carbonService.getPriorPeriodParams(currentUser, null, 2026, 1));

        assertEquals(ErrorCode.PARAM_ERROR, ex.getCode());
        verify(enterpriseRepository, never()).findByUserId(anyLong());
        verify(carbonReportRepository, never()).findPriorPeriodCandidates(
                anyLong(), anyInt(), any(), anyInt(), any(Pageable.class));
    }

    @Test
    @DisplayName("沿用上期-JSON 不可解析且全部失败时原因为格式不可解析")
    void testGetPriorPeriodParamsUnparsableJson() {
        CarbonReport broken = priorReport(90L, 2025, 4, ReportStatusEnum.APPROVED.getCode(),
                "CR2025Q4003", "not-a-json");

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of(broken));
        try {
            when(objectMapper.readTree("not-a-json")).thenThrow(new RuntimeException("bad json"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }

        PriorPeriodParamsResponse res = carbonService.getPriorPeriodParams(currentUser, null, 2026, 1);

        assertFalse(res.getFound());
        assertEquals("上期参数格式不可解析", res.getReason());
    }

    @Test
    @DisplayName("沿用上期-未关联企业时抛业务异常（与同类方法口径一致）")
    void testGetPriorPeriodParamsNoEnterprise() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.empty());

        assertThrows(CarbonException.class,
                () -> carbonService.getPriorPeriodParams(currentUser, null, 2026, 1));
        verify(carbonReportRepository, never()).findPriorPeriodCandidates(
                anyLong(), anyInt(), any(), anyInt(), any(Pageable.class));
    }

    @Test
    @DisplayName("沿用上期-季度传 0（年度报告）时归一为 null，只比较年度")
    void testGetPriorPeriodParamsAnnualNormalizesQuarter() {
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), isNull(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), isNull(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());

        PriorPeriodParamsResponse res = carbonService.getPriorPeriodParams(currentUser, null, 2026, 0);

        assertFalse(res.getFound());
        assertEquals("无上期报告", res.getReason());
        verify(carbonReportRepository).findPriorPeriodCandidates(
                eq(1L), eq(2026), isNull(), eq(4), any(Pageable.class));
    }

    @Test
    @DisplayName("沿用上期-提交人姓名查不到时留 null，不编造")
    void testGetPriorPeriodParamsSubmitterNameMissing() {
        CarbonReport prior = priorReport(88L, 2025, 4, ReportStatusEnum.APPROVED.getCode(),
                "CR2025Q4001", PRIOR_FULL_INPUTS);

        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.findPriorPeriodByStatus(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of());
        when(carbonReportRepository.findPriorPeriodCandidates(anyLong(), anyInt(), any(), anyInt(), any(Pageable.class)))
                .thenReturn(List.of(prior));
        when(userRepository.findById(7L)).thenReturn(Optional.empty());
        useRealObjectMapperFor(PRIOR_FULL_INPUTS);

        PriorPeriodParamsResponse res = carbonService.getPriorPeriodParams(currentUser, null, 2026, 1);

        assertTrue(res.getFound());
        assertNull(res.getSubmitterName(), "查不到姓名必须留 null，不能臆造");
    }

    // ==================== 排放强度合理性提示（判据 6 第二半 / REQ-P-09）====================

    /** 2026 年度 I 类机组基准值，与 V26__seed_power_benchmarks.sql 逐位一致 */
    private static final BigDecimal BENCHMARK_2026_CLASS_I = new BigDecimal("0.7894");

    private com.oaiss.chain.entity.IndustryBenchmark benchmark(BigDecimal value) {
        return com.oaiss.chain.entity.IndustryBenchmark.builder()
                .industryCode(com.oaiss.chain.entity.IndustryBenchmark.INDUSTRY_POWER)
                .unitType("I")
                .benchmarkYear(2026)
                .benchmarkKind(com.oaiss.chain.entity.IndustryBenchmark.KIND_GENERATION)
                .benchmarkValue(value)
                .benchmarkUnit("tCO2/MWh")
                .build();
    }

    @Test
    @DisplayName("getReport 详情路径：强度四字段来自 IndustryBenchmark 查询（INTENSITY_OUT_OF_RANGE）")
    void testGetReportEnrichesIntensityFromDetailPath() {
        testReport.setTotalEmission(new BigDecimal("1000"));
        testReport.setOutputQuantity(new BigDecimal("100"));
        testReport.setUnitType("I");
        testReport.setPeriodYear(2026);

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));
        when(industryBenchmarkRepository
                .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                        com.oaiss.chain.entity.IndustryBenchmark.INDUSTRY_POWER, "I", 2026,
                        com.oaiss.chain.entity.IndustryBenchmark.KIND_GENERATION))
                .thenReturn(Optional.of(benchmark(BENCHMARK_2026_CLASS_I)));

        CarbonReportResponse response = carbonService.getReport(currentUser, 1L);

        assertTrue(response.getIntensityAssessable());
        assertEquals(new BigDecimal("10.000000"), response.getIntensityTco2PerMwh());
        assertEquals("INTENSITY_OUT_OF_RANGE", response.getIntensityCode());
        assertNotNull(response.getIntensityDetail());
        assertTrue(response.getIntensityDetail().contains("0.7894"));
        // 配额依据五字段同步透出（来自实体，不额外查库）
        assertEquals(new BigDecimal("100"), response.getOutputQuantity());
        assertEquals("I", response.getUnitType());
        assertEquals(2026, response.getPeriodYear());
    }

    @Test
    @DisplayName("getReport 详情路径：缺基准值时 INTENSITY_NO_BENCHMARK，不抛异常")
    void testGetReportIntensityNoBenchmarkDoesNotThrow() {
        testReport.setTotalEmission(new BigDecimal("1000"));
        testReport.setOutputQuantity(new BigDecimal("1200"));
        testReport.setUnitType("II");
        testReport.setPeriodYear(2026);

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));
        when(industryBenchmarkRepository
                .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                        any(), any(), any(), any()))
                .thenReturn(Optional.empty());

        CarbonReportResponse response = carbonService.getReport(currentUser, 1L);

        assertFalse(response.getIntensityAssessable());
        assertEquals("INTENSITY_NO_BENCHMARK", response.getIntensityCode());
        assertNull(response.getIntensityDetail());
    }

    @Test
    @DisplayName("getReport 详情路径：outputQuantity 为空（配额开关关闭常态）→ INTENSITY_UNAVAILABLE，不抛异常")
    void testGetReportIntensityUnavailableWhenOutputMissing() {
        testReport.setTotalEmission(new BigDecimal("1000"));
        testReport.setOutputQuantity(null);
        testReport.setUnitType("I");
        testReport.setPeriodYear(2026);

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));

        CarbonReportResponse response = carbonService.getReport(currentUser, 1L);

        assertFalse(response.getIntensityAssessable());
        assertEquals("INTENSITY_UNAVAILABLE", response.getIntensityCode());
        // 产量为空时不查基准值（没有强度可比）
        verifyNoInteractions(industryBenchmarkRepository);
    }

    /**
     * 两数报告的详情端点端到端装配（REQ-S5-02 / T-21-06）。
     *
     * <p><b>存在理由：</b>上面三条强度用例都只改 {@code testReport} 的零星字段，
     * 没有一条同时把「三个排放字段 + 产量 + 机组类型 + 年度」按两数报告的形态摆齐，
     * 也就没有一条能证明「两数报告从库里读到详情响应」这条完整链路上，
     * 三个排数字段与强度四字段是同时正确填充的。</p>
     *
     * <p><b>为什么要断言带前缀的 {@code INTENSITY_NORMAL}：</b>仓库里没有
     * {@code IntensitySanityCode} 这个类型，也没有裸 {@code "NORMAL"} 这个值。
     * 前端按 {@code INTENSITY_*} 前缀分支渲染，裸值会静默不匹配 —— 不报错，只是不显示。
     * 这类错误在编译期和 500 日志里都看不见，只能靠断言逐字锁住。</p>
     */
    @Test
    @DisplayName("REQ-S5-02: getReport 详情对两数报告正确回填 scope1/scope2/total 与强度四字段")
    void getReport_twoNumberReport_enrichesIntensityFields() {
        testReport.setScope1Emission(new BigDecimal("7000.00"));
        testReport.setScope2Emission(new BigDecimal("570.30"));
        testReport.setTotalEmission(new BigDecimal("7570.30"));
        testReport.setOutputQuantity(new BigDecimal("10000.00"));
        testReport.setUnitType("I");
        testReport.setPeriodYear(2026);

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));
        when(industryBenchmarkRepository
                .findByIndustryCodeAndUnitTypeAndBenchmarkYearAndBenchmarkKindAndDeletedFalse(
                        com.oaiss.chain.entity.IndustryBenchmark.INDUSTRY_POWER, "I", 2026,
                        com.oaiss.chain.entity.IndustryBenchmark.KIND_GENERATION))
                .thenReturn(Optional.of(benchmark(new BigDecimal("0.8500"))));

        CarbonReportResponse response = carbonService.getReport(currentUser, 1L);

        // 两数载荷原样透出
        assertEquals(0, response.getScope1Emission().compareTo(new BigDecimal("7000.00")),
                "scope1 必须原样透出，实际: " + response.getScope1Emission());
        assertEquals(0, response.getScope2Emission().compareTo(new BigDecimal("570.30")),
                "scope2 必须原样透出，实际: " + response.getScope2Emission());
        assertEquals(0, response.getTotalEmission().compareTo(new BigDecimal("7570.30")),
                "total 必须原样透出，实际: " + response.getTotalEmission());

        // 强度四字段由 enrichIntensity 后置填充
        assertEquals(Boolean.TRUE, response.getIntensityAssessable(),
                "产量与基准值齐备，强度必须可评估");
        assertEquals("INTENSITY_NORMAL", response.getIntensityCode(),
                "必须是带前缀的 INTENSITY_NORMAL（裸 \"NORMAL\" 不存在），实际: "
                        + response.getIntensityCode());
        assertNotNull(response.getIntensityTco2PerMwh(), "NORMAL 也必须给出强度数值");
        assertEquals(0, response.getIntensityTco2PerMwh().compareTo(new BigDecimal("0.75703")),
                "强度 = 7570.30 ÷ 10000 = 0.75703，实际: " + response.getIntensityTco2PerMwh());
        assertNull(response.getIntensityDetail(), "NORMAL 不带可解释文案");
    }

    @Test
    @DisplayName("列表路径 toResponse 不查基准值（N+1 防护）：intensityCode 恒为 INTENSITY_NO_BENCHMARK")
    void testListPathNeverTouchesBenchmarkRepository() {
        Page<CarbonReport> page = new PageImpl<>(Arrays.asList(testReport));
        when(carbonReportRepository.search(any(), any(), any(), any(Pageable.class))).thenReturn(page);
        when(enterpriseRepository.findById(1L)).thenReturn(Optional.of(testEnterprise));

        Page<CarbonReportResponse> result = carbonService.listReports(null, null, null, 1, 10);

        assertEquals(1, result.getContent().size());
        CarbonReportResponse row = result.getContent().get(0);
        assertFalse(row.getIntensityAssessable());
        assertEquals("INTENSITY_NO_BENCHMARK", row.getIntensityCode());
        verifyNoInteractions(industryBenchmarkRepository);
    }

    @Test
    @DisplayName("非阻断：强度严重异常（100 万 MWh + 1 吨）时 reviewReport 仍然通过")
    void testReviewReportNotBlockedByOutOfRangeIntensity() {
        testReport.setStatus(ReportStatusEnum.SUBMITTED.getCode());
        testReport.setTotalEmission(BigDecimal.ONE);
        testReport.setOutputQuantity(new BigDecimal("1000000"));
        testReport.setUnitType("I");
        testReport.setPeriodYear(2026);
        ReviewRequest reviewRequest = new ReviewRequest(1L, ReportStatusEnum.APPROVED.getCode(), "Approved");

        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(blockchainService.commitReportSnapshot(any())).thenReturn("tx-auto-intensity");

        CarbonReportResponse response = carbonService.reviewReport(currentUser, reviewRequest);

        assertNotNull(response);
        assertEquals(ReportStatusEnum.ON_CHAIN.getCode(), response.getStatus());
        assertEquals("tx-auto-intensity", response.getBlockchainTxHash());
        // 审核链路不得因强度异常而查基准值或拒绝审核
        verifyNoInteractions(industryBenchmarkRepository);
    }

    // ==================== nationalStandardInputs 量级校验（13-06 / REQ-B-03） ====================

    /** 把 GJ/t 当 kJ/kg 填的最小越界载荷。 */
    private static final String OUT_OF_RANGE_NATIONAL_INPUTS =
            "{\"scope1\":[],\"nationalStandardInputs\":{\"templateType\":\"POWGEN_25\",\"rawCoalNcv\":22.0}}";

    @Test
    @DisplayName("createReport 拦截 nationalStandardInputs 量级越界（GJ/t 当 kJ/kg 填 22.0）")
    void createReport_rejectsOutOfRangeNationalStandardInputs() throws Exception {
        reportRequest.setEmissionData(OUT_OF_RANGE_NATIONAL_INPUTS);
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        stubRealReadTree();

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.createReport(currentUser, reportRequest));

        assertTrue(ex.getMessage().contains("原煤低位发热量"), "实际: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("5000 ~ 40000 kJ/kg"), "实际: " + ex.getMessage());
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("updateReport 同样拦截量级越界（两条入口都覆盖）")
    void updateReport_rejectsOutOfRangeNationalStandardInputs() throws Exception {
        reportRequest.setEmissionData(OUT_OF_RANGE_NATIONAL_INPUTS);
        testReport.setStatus(ReportStatusEnum.DRAFT.getCode());
        when(carbonReportRepository.findByIdAndDeletedFalse(1L)).thenReturn(Optional.of(testReport));
        stubRealReadTree();

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.updateReport(currentUser, 1L, reportRequest));

        assertTrue(ex.getMessage().contains("原煤低位发热量"), "实际: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("5000 ~ 40000 kJ/kg"), "实际: " + ex.getMessage());
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("不含 nationalStandardInputs 的载荷照旧成功（本阶段不扩展三列/计算器路径）")
    void createReport_acceptsLegacyEmissionDataWithoutNationalStandardInputs() {
        reportRequest.setEmissionData("{\"scope1\":2000}");
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenReturn(testReport);

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);

        assertNotNull(response);
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));
    }

    @Test
    @DisplayName("未知 templateType → 报「不支持模板类型」，不静默跳过全部量级校验")
    void createReport_rejectsUnknownTemplateType() throws Exception {
        reportRequest.setEmissionData(
                "{\"scope1\":[],\"nationalStandardInputs\":{\"templateType\":\"UNKNOWN\"}}");
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        stubRealReadTree();

        CarbonException ex = assertThrows(CarbonException.class,
                () -> carbonService.createReport(currentUser, reportRequest));

        assertTrue(ex.getMessage().contains("不支持模板类型"), "实际: " + ex.getMessage());
        verify(carbonReportRepository, never()).save(any());
    }

    @Test
    @DisplayName("0 值不判量级（模板语义：0 = 该燃料未启用）")
    void createReport_skipsZeroMagnitudeValues() throws Exception {
        reportRequest.setEmissionData(
                "{\"scope1\":2000,\"nationalStandardInputs\":{\"templateType\":\"POWGEN_25\",\"rawCoalNcv\":0}}");
        when(enterpriseRepository.findByUserId(1L)).thenReturn(Optional.of(testEnterprise));
        when(carbonReportRepository.save(any(CarbonReport.class))).thenReturn(testReport);
        stubRealReadTree();

        CarbonReportResponse response = carbonService.createReport(currentUser, reportRequest);

        assertNotNull(response);
        verify(carbonReportRepository, times(1)).save(any(CarbonReport.class));
    }

    /** 让 {@code objectMapper.readTree} 对任意字符串真实解析（量级校验与既有校验共用同一个 mapper）。 */
    private void stubRealReadTree() throws Exception {
        ObjectMapper realMapper = new ObjectMapper();
        lenient().when(objectMapper.readTree(any(String.class)))
                .thenAnswer(inv -> realMapper.readTree((String) inv.getArgument(0)));
    }

    /** 有钥但全验不过（篡改证据）。 */
    private static DigitalSignatureService.SignatureVerification noKeyMatch() {
        return new DigitalSignatureService.SignatureVerification(false, null, null, null, false,
                DigitalSignatureService.VerificationReason.NO_KEY_MATCH_ALL);
    }

    /** 快路径命中（任意一把钥）。 */
    private static DigitalSignatureService.SignatureVerification matched() {
        return new DigitalSignatureService.SignatureVerification(true, 1L, 1, 1, true,
                DigitalSignatureService.VerificationReason.MATCHED);
    }

}
