package com.oaiss.chain.integration;

import com.oaiss.chain.H2IntegrationTest;
import com.oaiss.chain.dto.*;
import com.oaiss.chain.entity.*;
import com.oaiss.chain.enums.*;
import com.oaiss.chain.repository.*;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Full-service integration tests simulating real business scenarios.
 * Covers end-to-end flows across all major modules.
 */
class BusinessScenarioTest extends H2IntegrationTest {

    @Autowired private UserRepository userRepository;
    @Autowired private EnterpriseRepository enterpriseRepository;
    @Autowired private QuotaAccountRepository quotaAccountRepository;
    @Autowired private CarbonReportRepository carbonReportRepository;
    @Autowired private TransactionRepository transactionRepository;
    @Autowired private CarbonCoinAccountRepository carbonCoinAccountRepository;
    @Autowired private CarbonCoinTransactionRepository carbonCoinTransactionRepository;
    @Autowired private CreditScoreRepository creditScoreRepository;
    @Autowired private CreditEventRepository creditEventRepository;
    @Autowired private CarbonNeutralProjectRepository carbonNeutralProjectRepository;
    @Autowired private RsaKeyPairRepository rsaKeyPairRepository;
    @Autowired private EmissionRatingRepository emissionRatingRepository;
    @Autowired private ReviewerRepository reviewerRepository;
    @Autowired private ThirdPartyOrgRepository thirdPartyOrgRepository;
    @Autowired private PasswordEncoder passwordEncoder;

    @Autowired private CarbonService carbonService;
    /** Phase 22：审核事件表，用于断言「驳回留了一行、轮次为 1」 */
    @Autowired private com.oaiss.chain.repository.ReportReviewHistoryRepository reportReviewHistoryRepository;
    @Autowired private TradeService tradeService;
    @Autowired private CarbonCoinService carbonCoinService;
    @Autowired private CreditScoreService creditScoreService;
    @Autowired private CarbonNeutralProjectService carbonNeutralProjectService;
    @Autowired private DigitalSignatureService digitalSignatureService;
    @Autowired private EmissionRatingService emissionRatingService;
    @Autowired private EnterpriseQualificationRepository enterpriseQualificationRepository;
    @Autowired private ReviewerQualificationRepository reviewerQualificationRepository;

    private User enterpriseUser;
    private User reviewerUser;
    private User adminUser;
    private User thirdPartyUser;
    private User buyerUser;
    private Enterprise enterprise;
    private Enterprise buyerEnterprise;
    private Reviewer reviewerRecord;

    @BeforeEach
    void setUp() {
        carbonReportRepository.deleteAll();
        transactionRepository.deleteAll();
        carbonCoinTransactionRepository.deleteAll();
        carbonCoinAccountRepository.deleteAll();
        creditEventRepository.deleteAll();
        creditScoreRepository.deleteAll();
        carbonNeutralProjectRepository.deleteAll();
        rsaKeyPairRepository.deleteAll();
        emissionRatingRepository.deleteAll();
        enterpriseQualificationRepository.deleteAll();
        reviewerQualificationRepository.deleteAll();
        enterpriseRepository.deleteAll();
        reviewerRepository.deleteAll();
        thirdPartyOrgRepository.deleteAll();
        userRepository.deleteAll();

        enterpriseUser = createUser("enterprise001", "Test123456", 1, "enterprise@example.com");
        reviewerUser = createUser("reviewer001", "Test123456", 2, "reviewer@example.com");
        adminUser = createUser("admin001", "Test123456", 4, "admin@example.com");
        thirdPartyUser = createUser("thirdparty001", "Test123456", 3, "thirdparty@example.com");
        buyerUser = createUser("enterprise002", "Test123456", 1, "buyer@example.com");

        enterprise = createEnterprise(enterpriseUser, "Test Enterprise", "91110000MA00ABCD12",
                new BigDecimal("10000"), new BigDecimal("5000"), new BigDecimal("5000"));
        buyerEnterprise = createEnterprise(buyerUser, "Buyer Enterprise", "91110000MA00ABCD13",
                new BigDecimal("8000"), new BigDecimal("2000"), new BigDecimal("6000"));

        // 真实系统里审核员有独立的 reviewer 档案（种子数据即如此）；测试夹具此前缺失，
        // 因为旧版审核路径不查资格证，缺了也不影响。门禁生效后必须补齐。
        reviewerRecord = reviewerRepository.save(Reviewer.builder()
                .userId(reviewerUser.getId())
                .name(reviewerUser.getRealName() == null ? reviewerUser.getUsername() : reviewerUser.getRealName())
                .organization("OAISS管理中心")
                .status(1)
                .build());

        // 证书门禁（2026-10-31）生效后，未持准入证书的企业不得提交报告、挂单、成交或充值。
        // 这些用例验证的是「合规主体」的业务闭环，因此测试夹具必须像真实系统一样先签发证书；
        // 否则它们测到的其实是「门禁拒绝」而非业务本身。
        grantAdmission(enterprise);
        grantAdmission(buyerEnterprise);
        grantReviewerQualification(reviewerUser);
    }

    /**
     * 为交易结算路径预置碳币账户。
     *
     * <p>结算走 buyQuota/sellQuota，要求账户已存在（找不到即 4002）；
     * 真实系统由注册流程建账，夹具按需补建。刻意不放进全局 setUp：
     * 部分用例（如充值用例）以「零余额」为前提，全局建账会改变它们的断言基线。</p>
     */
    private void ensureCoinAccount(Long userId, String balance) {
        if (carbonCoinAccountRepository.findByUserIdAndDeletedFalse(userId).isPresent()) {
            return;
        }
        carbonCoinAccountRepository.save(CarbonCoinAccount.builder()
                .userId(userId)
                .balance(new BigDecimal(balance))
                .totalRecharged(new BigDecimal(balance))
                .totalSpent(BigDecimal.ZERO)
                .status(1)
                .build());
    }

    /**
     * 建立健康的信誉分（>= TradeAuditProperties.minCreditScore，默认 40）。
     *
     * <p>W3 起 P2P 确认与拍卖同口径走风控分流：无信誉记录会被按「最低分」处理，
     * 从而命中 LOW_CREDIT 转人工。验证「正常成交路径」的用例必须先备好信誉分。</p>
     *
     * <p><b>参数是 enterpriseId 不是 userId</b>：CreditScore 按企业维度存储，
     * {@code getScoresByUserIds} 内部会先做 userId → enterpriseId 的两跳转换。
     * 用 userId 建记录会导致查不到而仍然转审（此处踩过一次）。</p>
     */
    private void ensureHealthyCredit(Long enterpriseId) {
        if (creditScoreRepository.findByEnterpriseIdAndDeletedFalse(enterpriseId).isPresent()) {
            return;
        }
        creditScoreRepository.save(CreditScore.builder()
                .enterpriseId(enterpriseId)
                .score(80)
                .level("GOOD")
                .tradeRestricted(false)
                .accountFrozen(false)
                .build());
    }

    private void grantAdmission(Enterprise target) {
        enterpriseQualificationRepository.save(EnterpriseQualification.builder()
                .enterpriseId(target.getId())
                .certificateNo("EA-TEST-" + target.getId())
                .issuedDate(java.time.LocalDate.now())
                .expiryDate(java.time.LocalDate.now().plusYears(1))
                .status(QualificationStatusEnum.ACTIVE.getCode())
                .build());
    }

    private void grantReviewerQualification(User user) {
        reviewerQualificationRepository.save(ReviewerQualification.builder()
                .reviewerId(reviewerRecord.getId())
                .qualificationType("碳排放审核资质")
                .certificateNo("RQ-TEST-" + reviewerRecord.getId())
                .issuedDate(java.time.LocalDate.now())
                .expiryDate(java.time.LocalDate.now().plusYears(1))
                .status(QualificationStatusEnum.ACTIVE.getCode())
                .build());
    }

    @Nested
    @DisplayName("Carbon Report Lifecycle")
    class CarbonReportLifecycle {

        @Test
        @DisplayName("Full lifecycle: draft -> submit -> approve")
        void fullReportLifecycle_Draft_Submit_Approve() {
            JwtUserDetails enterpriseDetails = createJwtDetails(enterpriseUser, "ENTERPRISE");
            CarbonReportRequest createRequest = CarbonReportRequest.builder()
                    .accountingPeriod("2025-Q1")
                    .title("Q1 2025 Carbon Report")
                    .reportType(1)
                    .emissionData("{\"scope1\":1000,\"scope2\":500,\"scope3\":200}")
                    .calculationMethod("GB/T 32150-2015")
                    .build();

            CarbonReportResponse draft = carbonService.createReport(enterpriseDetails, createRequest);
            assertNotNull(draft);
            assertEquals(ReportStatusEnum.DRAFT.getCode(), draft.getStatus());

            CarbonReportResponse submitted = carbonService.submitReport(enterpriseDetails, draft.getId());
            assertEquals(ReportStatusEnum.SUBMITTED.getCode(), submitted.getStatus());

            JwtUserDetails reviewerDetails = createJwtDetails(reviewerUser, "REVIEWER");
            ReviewRequest reviewRequest = ReviewRequest.builder()
                    .reportId(draft.getId())
                    .reviewResult(ReportStatusEnum.APPROVED.getCode())
                    .reviewComment("Approved")
                    .build();

            // W0 语义变更：Mock 模式不再伪造 txHash（历史上写入 tx_mock_ 假存证，
            // 实测在库里留下 11 份，对账页把它们当成已上链）。
            // 现在审核通过后，上链失败被 autoCommitToChain 捕获，报告停留在 APPROVED(3)，
            // 由 /carbon/certify 幂等补救入口重试。这才是「有链就上、没链不假装」。
            CarbonReportResponse approved = carbonService.reviewReport(reviewerDetails, reviewRequest);
            assertEquals(ReportStatusEnum.APPROVED.getCode(), approved.getStatus(),
                    "无真实 Fabric 时报告应停在审核通过，不得被 Mock 假装成已上链");

            CarbonReport savedReport = carbonReportRepository.findById(draft.getId()).orElse(null);
            assertNotNull(savedReport);
            assertEquals(ReportStatusEnum.APPROVED.getCode(), savedReport.getStatus());
            assertNull(savedReport.getBlockchainTxHash(),
                    "Mock 模式必须不产出任何 txHash，否则与真实存证无法区分");
        }

        @Test
        @DisplayName("Report rejected then resubmitted")
        void reportRejected_ThenResubmit() {
            JwtUserDetails enterpriseDetails = createJwtDetails(enterpriseUser, "ENTERPRISE");
            CarbonReportRequest createRequest = CarbonReportRequest.builder()
                    .accountingPeriod("2025-Q2")
                    .title("Q2 2025 Carbon Report")
                    .reportType(1)
                    .emissionData("{\"scope1\":800,\"scope2\":400,\"scope3\":150}")
                    .calculationMethod("GB/T 32150-2015")
                    .build();

            CarbonReportResponse draft = carbonService.createReport(enterpriseDetails, createRequest);
            // REQ-S4-03：重提不换编号。先把编号钉住，后面两处各断言一次——
            // 这是最容易被「重提顺手换个编号」的重构悄悄破坏的点。
            String reportNoAtDraft = draft.getReportNo();
            assertNotNull(reportNoAtDraft, "建报告必须产出 reportNo");

            carbonService.submitReport(enterpriseDetails, draft.getId());

            JwtUserDetails reviewerDetails = createJwtDetails(reviewerUser, "REVIEWER");
            ReviewRequest rejectRequest = ReviewRequest.builder()
                    .reportId(draft.getId())
                    .reviewResult(ReportStatusEnum.REJECTED.getCode())
                    .reviewComment("Incomplete data")
                    .build();

            CarbonReportResponse rejected = carbonService.reviewReport(reviewerDetails, rejectRequest);
            assertEquals(ReportStatusEnum.REJECTED.getCode(), rejected.getStatus());
            assertEquals(reportNoAtDraft, rejected.getReportNo(), "驳回不得改变报告编号");

            // Phase 22 / REQ-S6-03：驳回必须留一行审核事件，且轮次为 1。
            // 断言「行数与轮次」而不是「save 被调用过」——后者在「写了两行」时同样绿。
            var historyAfterReject =
                    reportReviewHistoryRepository.findByReportIdAndDeletedFalseOrderByRoundNoAsc(draft.getId());
            assertEquals(1, historyAfterReject.size(), "一次驳回必须恰好留一行审核事件");
            assertEquals(1, historyAfterReject.get(0).getRoundNo(), "首次审核轮次必须是 1");
            assertEquals(ReportStatusEnum.REJECTED.getCode(), historyAfterReject.get(0).getDecision());

            CarbonReportResponse resubmitted = carbonService.submitReport(enterpriseDetails, draft.getId());
            assertEquals(ReportStatusEnum.SUBMITTED.getCode(), resubmitted.getStatus());
            assertEquals(reportNoAtDraft, resubmitted.getReportNo(), "重提不得改变报告编号（REQ-S4-03）");
        }

        @Test
        @DisplayName("Non-enterprise user cannot create report")
        void nonEnterpriseUser_CannotCreateReport() {
            JwtUserDetails reviewerDetails = createJwtDetails(reviewerUser, "REVIEWER");
            CarbonReportRequest request = CarbonReportRequest.builder()
                    .accountingPeriod("2025-Q1")
                    .title("Test")
                    .reportType(1)
                    .emissionData("{\"scope1\":100}")
                    .build();

            assertThrows(Exception.class, () -> carbonService.createReport(reviewerDetails, request));
        }
    }

    @Nested
    @DisplayName("Carbon Trading")
    class CarbonTradingScenario {

        @Test
        @DisplayName("P2P trade: create -> confirm -> complete")
        void p2pTradeFullFlow_Create_Confirm_Complete() {
            JwtUserDetails sellerDetails = createJwtDetails(enterpriseUser, "ENTERPRISE");

            // W3 起 P2P 确认与拍卖同口径走风控分流：无信誉记录会被按「最低分」处理，
            // 从而命中 LOW_CREDIT 转人工审核（这是正确行为，不是缺陷）。
            // 本用例要验证的是「正常成交路径」，因此先给双方建立健康的信誉分。
            ensureHealthyCredit(enterprise.getId());
            ensureHealthyCredit(buyerEnterprise.getId());

            // 2026-11-03：P2P 挂单时冻结的是**卖方配额**（TradeService:131
            // quotaLedgerService.freeze），碳币在确认时才由买方支付。
            //
            // 买方的碳币是「此前卖配额所得」这一前置状态，不是本用例要验证的行为：
            // 企业没有自助充值入口（CarbonCoinController 的充值仅 ADMIN），
            // 合法持币路径就是 sellQuota 收款。若不备好，confirmTrade 会在
            // CarbonCoinService.validateBalance 处以「碳币余额不足」失败——
            // 那是夹具缺前置状态，不是业务缺陷。
            ensureCoinAccount(enterpriseUser.getId(), "10000.00");
            ensureCoinAccount(buyerUser.getId(), "20000.00");

            TradeRequest tradeRequest = TradeRequest.builder()
                    .tradeType(TradeTypeEnum.P2P.getCode())
                    .buyerId(buyerUser.getId())
                    .quantity(new BigDecimal("100"))
                    .unitPrice(new BigDecimal("50.00"))
                    .build();

            TradeResponse trade = tradeService.createP2PTrade(sellerDetails, tradeRequest);
            assertNotNull(trade);
            assertEquals(TradeStatusEnum.PENDING.getCode(), trade.getStatus());

            TradeResponse confirmed = tradeService.confirmTrade(trade.getId(), buyerUser.getId());
            assertEquals(TradeStatusEnum.COMPLETED.getCode(), confirmed.getStatus());

            // 交割对账：买方付 totalAmount=100×50=5000，卖方收同额（buyQuota/sellQuota 两行流水）
            BigDecimal totalAmount = new BigDecimal("5000");
            BigDecimal buyerBalance = carbonCoinAccountRepository
                    .findByUserIdAndDeletedFalse(buyerUser.getId()).orElseThrow().getBalance();
            BigDecimal sellerBalance = carbonCoinAccountRepository
                    .findByUserIdAndDeletedFalse(enterpriseUser.getId()).orElseThrow().getBalance();
            assertEquals(0, new BigDecimal("20000").subtract(totalAmount).compareTo(buyerBalance),
                    "买方余额应精确减少 totalAmount，实际: " + buyerBalance);
            assertEquals(0, new BigDecimal("10000").add(totalAmount).compareTo(sellerBalance),
                    "卖方余额应精确增加 totalAmount，实际: " + sellerBalance);

            Transaction savedTx = transactionRepository.findById(trade.getId()).orElse(null);
            assertNotNull(savedTx);
            assertEquals(TradeStatusEnum.COMPLETED.getCode(), savedTx.getStatus());
        }

        @Test
        @DisplayName("Seller can cancel pending trade")
        void sellerCanCancelPendingTrade() {
            // 2026-11-03：挂单要冻结碳币，卖方必须有余额
            ensureCoinAccount(enterpriseUser.getId(), "10000.00");
            JwtUserDetails sellerDetails = createJwtDetails(enterpriseUser, "ENTERPRISE");
            TradeRequest tradeRequest = TradeRequest.builder()
                    .tradeType(TradeTypeEnum.P2P.getCode())
                    .buyerId(buyerUser.getId())
                    .quantity(new BigDecimal("50"))
                    .unitPrice(new BigDecimal("45.00"))
                    .build();

            TradeResponse trade = tradeService.createP2PTrade(sellerDetails, tradeRequest);
            TradeResponse cancelled = tradeService.cancelTrade(trade.getId(), sellerDetails);
            assertEquals(TradeStatusEnum.CANCELLED.getCode(), cancelled.getStatus());
        }

        @Test
        @DisplayName("Cannot trade with self")
        void cannotTradeWithSelf() {
            JwtUserDetails sellerDetails = createJwtDetails(enterpriseUser, "ENTERPRISE");
            TradeRequest tradeRequest = TradeRequest.builder()
                    .tradeType(TradeTypeEnum.P2P.getCode())
                    .buyerId(enterpriseUser.getId())
                    .quantity(new BigDecimal("100"))
                    .unitPrice(new BigDecimal("50"))
                    .build();

            assertThrows(Exception.class, () -> tradeService.createP2PTrade(sellerDetails, tradeRequest));
        }
    }

    @Nested
    @DisplayName("Carbon Coin")
    class CarbonCoinScenario {

        @Test
        @DisplayName("Full flow: recharge -> balance")
        void carbonCoinFullFlow_Recharge_Balance() {
            // Create accounts first
            carbonCoinService.getOrCreateAccount(enterpriseUser.getId());
            carbonCoinService.getOrCreateAccount(buyerUser.getId());

            CarbonCoinRechargeRequest rechargeRequest = new CarbonCoinRechargeRequest();
            rechargeRequest.setAmount(new BigDecimal("10000"));
            rechargeRequest.setRemark("Initial recharge");

            carbonCoinService.recharge(enterpriseUser.getId(), rechargeRequest);

            CarbonCoinAccount account = carbonCoinAccountRepository.findByUserIdAndDeletedFalse(enterpriseUser.getId()).orElse(null);
            assertNotNull(account);
            assertEquals(0, new BigDecimal("10000").compareTo(account.getBalance()));





            List<CarbonCoinTransaction> transactions = carbonCoinTransactionRepository.findAll();
            assertTrue(transactions.size() >= 1);
        }
    }

    @Nested
    @DisplayName("Credit Score")
    class CreditScoreScenario {

        @Test
        @DisplayName("Full flow: init -> deduct -> bonus")
        void creditScoreFullFlow_Init_Deduct_Bonus() {
            CreditScore score = CreditScore.builder()
                    .enterpriseId(enterprise.getId())
                    .score(80)
                    .level("GOOD")
                    .build();
            creditScoreRepository.save(score);

            creditScoreService.deductPoints(enterprise.getId(), 1, "Incomplete data", adminUser.getId(), null);

            CreditScore updatedScore = creditScoreRepository.findByEnterpriseIdAndDeletedFalse(enterprise.getId()).orElse(null);
            assertNotNull(updatedScore);
            assertTrue(updatedScore.getScore() < 80, "Score should decrease after deduction");

            creditScoreService.addBonusPoints(enterprise.getId(), 10, "Active participation", adminUser.getId());

            CreditScore finalScore = creditScoreRepository.findByEnterpriseIdAndDeletedFalse(enterprise.getId()).orElse(null);
            assertNotNull(finalScore);
            assertTrue(finalScore.getScore() > updatedScore.getScore(), "Score should increase after bonus");

            List<CreditEvent> events = creditEventRepository.findAll();
            assertTrue(events.size() >= 2);
        }
    }

    @Nested
    @DisplayName("Carbon Neutral Project")
    class CarbonNeutralProjectScenario {

        @Test
        @DisplayName("Full lifecycle: create -> submit -> approve -> implement")
        void projectFullLifecycle_Create_Submit_Review_Start() {
            JwtUserDetails enterpriseDetails = createJwtDetails(enterpriseUser, "ENTERPRISE");
            CarbonNeutralProjectRequest createRequest = CarbonNeutralProjectRequest.builder()
                    .projectName("Forestry Carbon Sink")
                    .projectType(1)
                    .description("Afforestation project in Inner Mongolia")
                    .expectedReduction(new BigDecimal("5000"))
                    .location("Inner Mongolia")
                    .build();

            CarbonNeutralProjectResponse project = carbonNeutralProjectService.createProject(enterpriseDetails, createRequest);
            assertNotNull(project);
            assertEquals(0, project.getStatus());

            CarbonNeutralProjectResponse submitted = carbonNeutralProjectService.submitForReview(enterpriseDetails, project.getId());
            assertEquals(1, submitted.getStatus());

            JwtUserDetails reviewerDetails = createJwtDetails(reviewerUser, "REVIEWER");
            CarbonNeutralProjectResponse reviewed = carbonNeutralProjectService.reviewProject(reviewerDetails, project.getId(), true, "Approved");
            assertEquals(2, reviewed.getStatus());

            CarbonNeutralProjectResponse started = carbonNeutralProjectService.startImplementation(enterpriseDetails, project.getId());
            assertEquals(3, started.getStatus());

            CarbonNeutralProject savedProject = carbonNeutralProjectRepository.findById(project.getId()).orElse(null);
            assertNotNull(savedProject);
            assertEquals(3, savedProject.getStatus());
        }

        @Test
        @DisplayName("Project rejected then resubmitted")
        void projectRejected_CanResubmit() {
            JwtUserDetails enterpriseDetails = createJwtDetails(enterpriseUser, "ENTERPRISE");
            CarbonNeutralProjectRequest createRequest = CarbonNeutralProjectRequest.builder()
                    .projectName("Energy Retrofit")
                    .projectType(4)
                    .description("Factory energy retrofit")
                    .expectedReduction(new BigDecimal("2000"))
                    .location("Shanghai")
                    .build();

            CarbonNeutralProjectResponse project = carbonNeutralProjectService.createProject(enterpriseDetails, createRequest);
            carbonNeutralProjectService.submitForReview(enterpriseDetails, project.getId());

            JwtUserDetails reviewerDetails = createJwtDetails(reviewerUser, "REVIEWER");
            CarbonNeutralProjectResponse rejected = carbonNeutralProjectService.reviewProject(reviewerDetails, project.getId(), false, "Needs more detail");
            assertEquals(6, rejected.getStatus());

            CarbonNeutralProjectResponse resubmitted = carbonNeutralProjectService.submitForReview(enterpriseDetails, project.getId());
            assertEquals(1, resubmitted.getStatus());
        }
    }

    @Nested
    @DisplayName("Digital Signature")
    class DigitalSignatureScenario {

        @Test
        @DisplayName("Full flow: generate key -> sign -> verify")
        void signatureFullFlow_Generate_Sign_Verify() {
            RsaKeyPairResponse keyPair = digitalSignatureService.generateKeyPair(enterpriseUser.getId());
            assertNotNull(keyPair);
            assertNotNull(keyPair.getPublicKey());

            String reportData = "{\"reportId\":\"RPT-2025-001\",\"totalEmission\":1700,\"period\":\"2025-Q1\"}";
            SignatureResult signResult = digitalSignatureService.signReport(enterpriseUser.getId(), reportData);
            assertNotNull(signResult);
            assertNotNull(signResult.getSignature());

            boolean isValid = digitalSignatureService.verifySignature(enterpriseUser.getId(), reportData, signResult.getSignature());
            assertTrue(isValid);

            boolean isTampered = digitalSignatureService.verifySignature(enterpriseUser.getId(),
                    "{\"reportId\":\"RPT-2025-001\",\"totalEmission\":9999,\"period\":\"2025-Q1\"}",
                    signResult.getSignature());
            assertFalse(isTampered);
        }
    }

    @Nested
    @DisplayName("Emission Rating")
    class EmissionRatingScenario {

        @Test
        @DisplayName("Full flow: generate rating -> query history -> ranking")
        void emissionRatingFullFlow_Generate_History_Ranking() {
            EmissionRating rating = emissionRatingService.rateEnterprise(
                    enterprise.getId(), "2025",
                    new BigDecimal("5000"), new BigDecimal("10000"),
                    adminUser.getId());
            assertNotNull(rating);
            assertNotNull(rating.getRatingLevel());

            List<EmissionRating> history = emissionRatingService.getEnterpriseRatings(enterprise.getId());
            assertFalse(history.isEmpty());

            List<EmissionRating> rankings = emissionRatingService.getIndustryRanking("2025");
            assertNotNull(rankings);
        }
    }

    @Nested
    @DisplayName("Cross-Service Business Flow")
    class CrossServiceBusinessFlow {

        @Test
        @DisplayName("Full chain: report -> trade -> coin -> credit")
        void fullBusinessChain_Report_Trade_Coin_Credit() {
            // Step 1: Create and approve carbon report
            JwtUserDetails enterpriseDetails = createJwtDetails(enterpriseUser, "ENTERPRISE");
            CarbonReportRequest reportRequest = CarbonReportRequest.builder()
                    .accountingPeriod("2025-Q1")
                    .title("Annual Carbon Report")
                    .reportType(2)
                    .emissionData("{\"scope1\":1200,\"scope2\":600,\"scope3\":300}")
                    .calculationMethod("GB/T 32150-2015")
                    .build();

            CarbonReportResponse report = carbonService.createReport(enterpriseDetails, reportRequest);
            carbonService.submitReport(enterpriseDetails, report.getId());

            JwtUserDetails reviewerDetails = createJwtDetails(reviewerUser, "REVIEWER");
            ReviewRequest approveRequest = ReviewRequest.builder()
                    .reportId(report.getId())
                    .reviewResult(ReportStatusEnum.APPROVED.getCode())
                    .reviewComment("Approved")
                    .build();
            carbonService.reviewReport(reviewerDetails, approveRequest);

            // Step 2: Create P2P trade
            // W3：无信誉记录会被按最低分处理而转人工审核，本用例验证完整业务链，
            // 故先备好双方健康信誉分。
            ensureHealthyCredit(enterprise.getId());
            ensureHealthyCredit(buyerEnterprise.getId());

            // 挂单时冻结的是卖方配额（TradeService:131），碳币在确认时由买方支付。
            // 买方的碳币属前置状态（合法路径是此前 sellQuota 收款；企业无自助充值，
            // CarbonCoinController 的充值仅 ADMIN）。夹具不备好会让 confirmTrade
            // 在 validateBalance 处以「碳币余额不足」失败，那是夹具缺前置状态。
            ensureCoinAccount(enterpriseUser.getId(), "20000.00");
            ensureCoinAccount(buyerUser.getId(), "20000.00");

            TradeRequest tradeRequest = TradeRequest.builder()
                    .tradeType(TradeTypeEnum.P2P.getCode())
                    .buyerId(buyerUser.getId())
                    .quantity(new BigDecimal("200"))
                    .unitPrice(new BigDecimal("55.00"))
                    .build();

            TradeResponse trade = tradeService.createP2PTrade(enterpriseDetails, tradeRequest);

            // Step 3: Buyer confirms trade
            tradeService.confirmTrade(trade.getId(), buyerUser.getId());

            // Step 4: 碳币充值已下线（recharge 端点移除）。
            // 此处仅为后续断言准备账户，余额由 ensureCoinAccount 的初始值提供。

            // Step 5: Add credit bonus
            creditScoreService.addBonusPoints(enterprise.getId(), 5, "Completed report and trade", adminUser.getId());

            // Verify final state
            Transaction completedTrade = transactionRepository.findById(trade.getId()).orElse(null);
            assertNotNull(completedTrade);
            assertEquals(TradeStatusEnum.COMPLETED.getCode(), completedTrade.getStatus());

            // 结算口径（对齐 TradeService.confirmTrade:233-234 的实际调用）：
            //   buyQuota(买方, totalAmount)  → 买方碳币 −totalAmount
            //   sellQuota(卖方, totalAmount) → 卖方碳币 +totalAmount
            // totalAmount = 200 × 55 = 11000。
            //
            // 此前的注释与断言（「碳币换碳币、无计价关系，卖方 20000−200=19800」）
            // 与代码不符：代码确有计价与双边划转，19800 永远到不了（该用例此前在
            // buyQuota 因买方零余额就失败，断言从未被执行过，所以失真没被发现）。
            BigDecimal totalAmount = new BigDecimal("11000");
            CarbonCoinAccount sellerCoin = carbonCoinAccountRepository
                    .findByUserIdAndDeletedFalse(enterpriseUser.getId()).orElse(null);
            assertNotNull(sellerCoin);
            assertEquals(0, new BigDecimal("20000").add(totalAmount).compareTo(sellerCoin.getBalance()),
                    "卖方余额应为 20000 + 11000（卖出配额收款），实际: " + sellerCoin.getBalance());

            CarbonCoinAccount buyerCoin = carbonCoinAccountRepository
                    .findByUserIdAndDeletedFalse(buyerUser.getId()).orElse(null);
            assertNotNull(buyerCoin);
            assertEquals(0, new BigDecimal("20000").subtract(totalAmount).compareTo(buyerCoin.getBalance()),
                    "买方余额应为 20000 − 11000（买入配额付款），实际: " + buyerCoin.getBalance());

            CreditScore creditScore = creditScoreRepository.findByEnterpriseIdAndDeletedFalse(enterprise.getId()).orElse(null);
            assertNotNull(creditScore);
            assertTrue(creditScore.getScore() >= 80, "Credit score should be at least 80 after bonus");
        }
    }

    // ==================== Helper Methods ====================

    private User createUser(String username, String password, int userType, String email) {
        User user = User.builder()
                .username(username)
                .password(passwordEncoder.encode(password))
                .email(email)
                .phone("1380013" + String.format("%04d", Math.abs(username.hashCode()) % 10000))
                .realName("Test User " + username)
                .userType(userType)
                .status(1)
                .build();
        return userRepository.save(user);
    }

    private Enterprise createEnterprise(User user, String name, String creditCode,
                                         BigDecimal quota, BigDecimal used, BigDecimal tradable) {
        Enterprise ent = Enterprise.builder()
                .userId(user.getId())
                .enterpriseName(name)
                .creditCode(creditCode)
                .address("123 Test Street")
                .contactPerson("Test Contact")
                .contactPhone("13800138000")
                .industry("Power")
                .certStatus(1)
                .build();
        Enterprise saved = enterpriseRepository.save(ent);
        // 余额的唯一真相源是 quota_account（enterprise 的四个余额列已在 Phase 17 删除）。
        // 恒等式 total = used + tradable + frozen：此处 frozen 取零。
        quotaAccountRepository.save(QuotaAccount.builder()
                .enterpriseId(saved.getId())
                .total(quota)
                .used(used)
                .tradable(tradable)
                .frozen(BigDecimal.ZERO)
                .build());
        return saved;
    }

    private JwtUserDetails createJwtDetails(User user, String role) {
        return JwtUserDetails.builder()
                .userId(user.getId())
                .username(user.getUsername())
                .roles(List.of(role))
                .build();
    }
}
