package com.oaiss.chain.service;

import com.oaiss.chain.dto.CopilotContextResponse;
import com.oaiss.chain.entity.AuctionOrder;
import com.oaiss.chain.entity.CarbonNeutralProject;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.TradeAudit;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.exception.AuthorizationException;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.exception.TradeException;
import com.oaiss.chain.repository.AuctionOrderRepository;
import com.oaiss.chain.repository.CarbonNeutralProjectRepository;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.TradeAuditRepository;
import com.oaiss.chain.repository.TransactionRepository;
import com.oaiss.chain.security.JwtUserDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CopilotContextService 归属矩阵测试。
 *
 * <p>表格即验收口径（11-02 Task 2）：每类实体都按
 * 「先判存在 → 再判归属/队列范围」执行，越权一律 2004。
 * 每个用例都显式 verify 关键仓储被调用，避免「恰好抛了异常但原因不对」。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CopilotContextService 归属矩阵")
class CopilotContextServiceTest {

    private static final long MY_USER_ID = 10L;
    private static final long MY_ENTERPRISE_ID = 1L;

    @Mock
    private CarbonReportRepository carbonReportRepository;
    @Mock
    private EnterpriseRepository enterpriseRepository;
    @Mock
    private TransactionRepository transactionRepository;
    @Mock
    private AuctionOrderRepository auctionOrderRepository;
    @Mock
    private CarbonNeutralProjectRepository carbonNeutralProjectRepository;
    @Mock
    private TradeAuditRepository tradeAuditRepository;

    private CopilotContextService service;

    @BeforeEach
    void setUp() {
        service = new CopilotContextService(
                carbonReportRepository, enterpriseRepository,
                transactionRepository, auctionOrderRepository,
                carbonNeutralProjectRepository, tradeAuditRepository);
    }

    // ==================== 测试夹具 ====================

    private JwtUserDetails user(String... roles) {
        return JwtUserDetails.builder()
                .userId(MY_USER_ID)
                .username("u")
                .userType(1)
                .roles(List.of(roles))
                .enterpriseId(MY_ENTERPRISE_ID)
                .enabled(true)
                .build();
    }

    private Enterprise myEnterprise() {
        Enterprise e = Enterprise.builder()
                .userId(MY_USER_ID)
                .enterpriseName("示例碳业")
                .creditCode("91310000TEST01")
                .industry("电力")
                .scale("中型")
                .build();
        e.setId(MY_ENTERPRISE_ID);
        return e;
    }

    private Transaction trade(Long id, Long sellerId, Long buyerId) {
        Transaction t = Transaction.builder()
                .tradeNo("TRD-0001")
                .tradeType(2)
                .sellerId(sellerId)
                .buyerId(buyerId)
                .quantity(new BigDecimal("10.0000"))
                .unitPrice(new BigDecimal("55.00"))
                .totalAmount(new BigDecimal("550.00"))
                .status(2)
                .build();
        t.setId(id);
        return t;
    }

    private AuctionOrder order(Long id, Long userId) {
        AuctionOrder o = AuctionOrder.builder()
                .orderNo("AUC-0001")
                .userId(userId)
                .direction(1)
                .quantity(new BigDecimal("20.0000"))
                .price(new BigDecimal("56.00"))
                .matchedQuantity(new BigDecimal("5.0000"))
                .status(1)
                .build();
        o.setId(id);
        return o;
    }

    private CarbonNeutralProject project(Long id, Long ownerId, int status, int verificationStatus) {
        CarbonNeutralProject p = CarbonNeutralProject.builder()
                .projectNo("CNP-2026-0001")
                .projectName("某林场碳汇项目")
                .projectType(1)
                .ownerId(ownerId)
                .expectedReduction(new BigDecimal("1000.0000"))
                .actualReduction(new BigDecimal("300.0000"))
                .status(status)
                .verificationStatus(verificationStatus)
                .build();
        p.setId(id);
        return p;
    }

    private TradeAudit audit(Long id, Long tradeId, int auditStatus) {
        TradeAudit a = TradeAudit.builder()
                .tradeId(tradeId)
                .auditStatus(auditStatus)
                .riskReasons("[\"LARGE_AMOUNT\"]")
                .build();
        a.setId(id);
        return a;
    }

    private CarbonReport report(Long id, Long enterpriseId, int status) {
        CarbonReport r = CarbonReport.builder()
                .reportNo("RPT-0001")
                .enterpriseId(enterpriseId)
                .submitterId(MY_USER_ID)
                .accountingPeriod("2024")
                .title("年度报告")
                .reportType(2)
                .emissionData("{}")
                .totalEmission(new BigDecimal("100.0000"))
                .status(status)
                .build();
        r.setId(id);
        return r;
    }

    private void stubMyEnterprise() {
        when(enterpriseRepository.findByUserId(MY_USER_ID)).thenReturn(Optional.of(myEnterprise()));
    }

    // ==================== 分发与未知类型 ====================

    @Test
    @DisplayName("未知 entityType 抛 1001，不静默返回空对象")
    void resolve_unknownType_throwsParamError() {
        assertThatThrownBy(() -> service.resolve("p", "WIDGET", 1L, user("ADMIN")))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getCode())
                .isEqualTo(1001);
    }

    @ParameterizedTest(name = "{0} 分发到对应解析分支")
    @CsvSource({"REPORT", "TRADE", "AUCTION_ORDER", "CARBON_NEUTRAL_PROJECT", "TRADE_AUDIT", "ENTERPRISE"})
    @DisplayName("六类实体都能走到具体分支（不存在时抛各自口径的错误码，而非 1001）")
    void resolve_allSixTypesReachTheirBranch(String entityType) {
        // 六个分支的「不存在」错误码都不是 1001——能走到分支即说明分发覆盖
        assertThatThrownBy(() -> service.resolve("p", entityType, 999L, user("ADMIN")))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isNotEqualTo(1001));
    }

    // ==================== REPORT ====================

    @Nested
    @DisplayName("REPORT")
    class ReportContext {

        @Test
        @DisplayName("企业读本企业报告通过")
        void enterprise_ownReport_allowed() {
            stubMyEnterprise();
            when(carbonReportRepository.findByIdAndDeletedFalse(1L))
                    .thenReturn(Optional.of(report(1L, MY_ENTERPRISE_ID, 3)));
            when(enterpriseRepository.findById(MY_ENTERPRISE_ID)).thenReturn(Optional.of(myEnterprise()));

            CopilotContextResponse response = service.resolve("p", "REPORT", 1L, user("ENTERPRISE"));

            assertThat(response.getSummary()).containsKeys(
                    "reportNo", "title", "accountingPeriod", "totalEmission",
                    "scope1Emission", "scope2Emission", "enterpriseName", "status");
            verify(carbonReportRepository).findByIdAndDeletedFalse(1L);
        }

        @Test
        @DisplayName("企业读他人报告抛 2004")
        void enterprise_otherReport_denied() {
            stubMyEnterprise();
            when(carbonReportRepository.findByIdAndDeletedFalse(2L))
                    .thenReturn(Optional.of(report(2L, 99L, 3)));

            assertThatThrownBy(() -> service.resolve("p", "REPORT", 2L, user("ENTERPRISE")))
                    .isInstanceOf(AuthorizationException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(2004);
        }

        @Test
        @DisplayName("审核员读 status=3 报告抛 2004，读 status=2 通过")
        void reviewer_queueScope() {
            when(carbonReportRepository.findByIdAndDeletedFalse(3L))
                    .thenReturn(Optional.of(report(3L, 99L, 3)));
            when(carbonReportRepository.findByIdAndDeletedFalse(4L))
                    .thenReturn(Optional.of(report(4L, 99L, 2)));

            assertThatThrownBy(() -> service.resolve("p", "REPORT", 3L, user("REVIEWER")))
                    .isInstanceOf(AuthorizationException.class);

            CopilotContextResponse ok = service.resolve("p", "REPORT", 4L, user("REVIEWER"));
            assertThat(ok.getStatusCode()).isEqualTo(2);
        }

        /**
         * REQ-S5-03：两数报告没有过程排放键时，上下文载荷保持「未申报」而非伪造 0。
         *
         * <p><b>为什么这条必须存在：</b>{@code CopilotContextService} 是
         * {@code parseProcessEmissions} 的跨服务消费方——它把 {@code [0]} 塞进
         * {@code summary.desulfEmission}，而 {@code CopilotController.sanitizeReportAnalysis}
         * 会用它覆盖浏览器上报的 {@code desulf_emission}。语义从 ZERO 改成 null 后，
         * 如果这里悄悄归一成 0，AI 复核的叙述里就会出现一个企业从未申报过的脱硫量。</p>
         *
         * <p><b>所选语义：保留 null。</b>由 {@code overrideOrRemove} 把浏览器上报的同名键
         * 一并删除——「服务端无法证实」不等于「就是 0」，更不允许客户端自己填。</p>
         */
        @Test
        @DisplayName("REQ-S5-03: 两数报告无过程排放键时不抛 NPE，desulfEmission 保持 null（不归一成 0）")
        void toReportContext_twoNumberReportWithoutProcessKeys_doesNotThrowAndKeepsExplicitSemantics() {
            stubMyEnterprise();
            CarbonReport twoNumber = report(6L, MY_ENTERPRISE_ID, 3);
            // 两数报告的真实形态：只有两个数值 + 因子三要素，没有任何过程排放键
            twoNumber.setEmissionData("{\"scope1\":2000,\"scope2\":24000,"
                    + "\"nationalStandardInputs\":{\"gridEmissionFactor\":0.5703}}");
            when(carbonReportRepository.findByIdAndDeletedFalse(6L)).thenReturn(Optional.of(twoNumber));
            when(enterpriseRepository.findById(MY_ENTERPRISE_ID)).thenReturn(Optional.of(myEnterprise()));

            CopilotContextResponse response = assertDoesNotThrow(
                    () -> service.resolve("p", "REPORT", 6L, user("ENTERPRISE")),
                    "两数报告缺少过程排放键不得导致 NPE");

            assertThat(response.getSummary()).containsKey("desulfEmission");
            assertThat(response.getSummary().get("desulfEmission"))
                    .as("未申报必须保持 null；若为 0 就是把从未申报的数字喂给 AI 叙述")
                    .isNull();
        }

        /**
         * 对照组：显式申报 0 吨脱硫时，上下文里必须是 {@code BigDecimal.ZERO} 而不是 null。
         *
         * <p>只有上一条时，把 {@code summary.put("desulfEmission", null)} 写死也能全绿；
         * 这条把「未申报」与「申报了 0」区分开，方向反一次同样会被发现。</p>
         */
        @Test
        @DisplayName("REQ-S5-03: 显式申报 0 吨脱硫时上下文取 ZERO，与未申报的 null 区分")
        void toReportContext_explicitZeroDesulf_keepsZeroNotNull() {
            stubMyEnterprise();
            CarbonReport zeroDesulf = report(7L, MY_ENTERPRISE_ID, 3);
            zeroDesulf.setEmissionData("{\"scope1\":2000,\"scope2\":24000,\"desulf\":0}");
            when(carbonReportRepository.findByIdAndDeletedFalse(7L)).thenReturn(Optional.of(zeroDesulf));
            when(enterpriseRepository.findById(MY_ENTERPRISE_ID)).thenReturn(Optional.of(myEnterprise()));

            CopilotContextResponse response =
                    service.resolve("p", "REPORT", 7L, user("ENTERPRISE"));

            assertThat(response.getSummary().get("desulfEmission"))
                    .as("显式申报的 0 必须原样保留，不得退化成「未申报」")
                    .isEqualTo(BigDecimal.ZERO);
        }
    }

    // ==================== TRADE ====================

    @Nested
    @DisplayName("TRADE")
    class TradeContext {

        @Test
        @DisplayName("企业读自己参与的交易通过")
        void enterprise_participant_allowed() {
            when(transactionRepository.findById(1L)).thenReturn(Optional.of(trade(1L, MY_USER_ID, 99L)));

            CopilotContextResponse response = service.resolve("p", "TRADE", 1L, user("ENTERPRISE"));

            assertThat(response.getLabel()).isEqualTo("TRD-0001");
            assertThat(response.getSummary()).containsKeys(
                    "tradeNo", "quantity", "unitPrice", "totalAmount", "tradeType", "status");
            assertThat(response.getStatusText()).isEqualTo("已完成");
        }

        @Test
        @DisplayName("企业读未参与的交易抛 2004")
        void enterprise_nonParticipant_denied() {
            when(transactionRepository.findById(2L)).thenReturn(Optional.of(trade(2L, 77L, 88L)));

            assertThatThrownBy(() -> service.resolve("p", "TRADE", 2L, user("ENTERPRISE")))
                    .isInstanceOf(AuthorizationException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(2004);
        }

        @Test
        @DisplayName("交易不存在抛 4000")
        void missingTrade_throwsTradeNotFound() {
            when(transactionRepository.findById(3L)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.resolve("p", "TRADE", 3L, user("ADMIN")))
                    .isInstanceOf(TradeException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(4000);
        }
    }

    // ==================== AUCTION_ORDER ====================

    @Nested
    @DisplayName("AUCTION_ORDER")
    class AuctionOrderContext {

        @Test
        @DisplayName("企业读自己的挂单通过")
        void enterprise_ownOrder_allowed() {
            when(auctionOrderRepository.findById(1L)).thenReturn(Optional.of(order(1L, MY_USER_ID)));

            CopilotContextResponse response = service.resolve("p", "AUCTION_ORDER", 1L, user("ENTERPRISE"));

            assertThat(response.getLabel()).isEqualTo("AUC-0001");
            assertThat(response.getSummary()).containsKeys(
                    "orderNo", "direction", "quantity", "price",
                    "matchedQuantity", "remainingQuantity", "status");
            assertThat(response.getStatusText()).isEqualTo("部分匹配");
        }

        @Test
        @DisplayName("企业读他人挂单抛 2004")
        void enterprise_otherOrder_denied() {
            when(auctionOrderRepository.findById(2L)).thenReturn(Optional.of(order(2L, 99L)));

            assertThatThrownBy(() -> service.resolve("p", "AUCTION_ORDER", 2L, user("ENTERPRISE")))
                    .isInstanceOf(AuthorizationException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(2004);
        }

        @Test
        @DisplayName("审核员读挂单抛 2004（不在其职责面）")
        void reviewer_denied() {
            when(auctionOrderRepository.findById(3L)).thenReturn(Optional.of(order(3L, MY_USER_ID)));

            assertThatThrownBy(() -> service.resolve("p", "AUCTION_ORDER", 3L, user("REVIEWER")))
                    .isInstanceOf(AuthorizationException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(2004);
        }

        @Test
        @DisplayName("挂单不存在抛 1002")
        void missingOrder_throwsNotFound() {
            when(auctionOrderRepository.findById(4L)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.resolve("p", "AUCTION_ORDER", 4L, user("ADMIN")))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(1002);
            verifyNoInteractions(transactionRepository);
        }
    }

    // ==================== CARBON_NEUTRAL_PROJECT ====================

    @Nested
    @DisplayName("CARBON_NEUTRAL_PROJECT")
    class ProjectContext {

        @Test
        @DisplayName("企业读自己的项目通过")
        void enterprise_ownProject_allowed() {
            stubMyEnterprise();
            when(carbonNeutralProjectRepository.findById(1L))
                    .thenReturn(Optional.of(project(1L, MY_ENTERPRISE_ID, 2, 1)));

            CopilotContextResponse response =
                    service.resolve("p", "CARBON_NEUTRAL_PROJECT", 1L, user("ENTERPRISE"));

            assertThat(response.getLabel()).isEqualTo("某林场碳汇项目");
            assertThat(response.getSummary()).containsKeys(
                    "projectNo", "projectName", "expectedReduction",
                    "actualReduction", "status", "verificationStatus");
        }

        @Test
        @DisplayName("企业读他人项目抛 2004")
        void enterprise_otherProject_denied() {
            stubMyEnterprise();
            when(carbonNeutralProjectRepository.findById(2L))
                    .thenReturn(Optional.of(project(2L, 99L, 2, 1)));

            assertThatThrownBy(() -> service.resolve("p", "CARBON_NEUTRAL_PROJECT", 2L, user("ENTERPRISE")))
                    .isInstanceOf(AuthorizationException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(2004);
        }

        @Test
        @DisplayName("审核员读 verificationStatus=1 通过、=2 抛 2004")
        void reviewer_verificationScope() {
            when(carbonNeutralProjectRepository.findById(3L))
                    .thenReturn(Optional.of(project(3L, 99L, 2, 1)));
            when(carbonNeutralProjectRepository.findById(4L))
                    .thenReturn(Optional.of(project(4L, 99L, 2, 2)));

            CopilotContextResponse ok = service.resolve("p", "CARBON_NEUTRAL_PROJECT", 3L, user("REVIEWER"));
            assertThat(ok.getStatusCode()).isEqualTo(2);

            assertThatThrownBy(() -> service.resolve("p", "CARBON_NEUTRAL_PROJECT", 4L, user("REVIEWER")))
                    .isInstanceOf(AuthorizationException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(2004);
        }

        @Test
        @DisplayName("项目不存在抛 3002")
        void missingProject_throws3002() {
            when(carbonNeutralProjectRepository.findById(5L)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.resolve("p", "CARBON_NEUTRAL_PROJECT", 5L, user("ADMIN")))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(3002);
        }
    }

    // ==================== TRADE_AUDIT ====================

    @Nested
    @DisplayName("TRADE_AUDIT")
    class TradeAuditContext {

        @Test
        @DisplayName("审核员读 auditStatus=1 通过、=2 抛 2004")
        void reviewer_pendingScope() {
            when(tradeAuditRepository.findById(1L)).thenReturn(Optional.of(audit(1L, 100L, 1)));
            when(tradeAuditRepository.findById(2L)).thenReturn(Optional.of(audit(2L, 100L, 2)));

            CopilotContextResponse ok = service.resolve("p", "TRADE_AUDIT", 1L, user("REVIEWER"));
            assertThat(ok.getStatusCode()).isEqualTo(1);
            assertThat(ok.getSummary()).containsKeys("tradeId", "auditStatus", "riskReasons");

            assertThatThrownBy(() -> service.resolve("p", "TRADE_AUDIT", 2L, user("REVIEWER")))
                    .isInstanceOf(AuthorizationException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(2004);
        }

        @Test
        @DisplayName("第三方监管读审核记录抛 2004（监管不参与成交裁决）")
        void thirdParty_denied() {
            when(tradeAuditRepository.findById(3L)).thenReturn(Optional.of(audit(3L, 100L, 1)));

            assertThatThrownBy(() -> service.resolve("p", "TRADE_AUDIT", 3L, user("THIRD_PARTY")))
                    .isInstanceOf(AuthorizationException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(2004);
            verifyNoInteractions(transactionRepository);
        }

        @Test
        @DisplayName("企业读底层交易参与方的审核记录通过，非参与方抛 2004")
        void enterprise_participantOnly() {
            when(tradeAuditRepository.findById(4L)).thenReturn(Optional.of(audit(4L, 100L, 2)));
            when(transactionRepository.findById(100L))
                    .thenReturn(Optional.of(trade(100L, 77L, MY_USER_ID)));

            CopilotContextResponse ok = service.resolve("p", "TRADE_AUDIT", 4L, user("ENTERPRISE"));
            assertThat(ok.getSummary()).containsEntry("tradeId", 100L);

            when(tradeAuditRepository.findById(5L)).thenReturn(Optional.of(audit(5L, 200L, 2)));
            when(transactionRepository.findById(200L))
                    .thenReturn(Optional.of(trade(200L, 77L, 88L)));

            assertThatThrownBy(() -> service.resolve("p", "TRADE_AUDIT", 5L, user("ENTERPRISE")))
                    .isInstanceOf(AuthorizationException.class);
        }

        @Test
        @DisplayName("审核记录不存在抛 1002")
        void missingAudit_throwsNotFound() {
            when(tradeAuditRepository.findById(6L)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.resolve("p", "TRADE_AUDIT", 6L, user("ADMIN")))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(1002);
        }
    }

    // ==================== ENTERPRISE ====================

    @Nested
    @DisplayName("ENTERPRISE")
    class EnterpriseContext {

        @Test
        @DisplayName("企业读本人企业通过")
        void enterprise_own_allowed() {
            Enterprise mine = myEnterprise();
            when(enterpriseRepository.findById(MY_ENTERPRISE_ID)).thenReturn(Optional.of(mine));

            CopilotContextResponse response =
                    service.resolve("p", "ENTERPRISE", MY_ENTERPRISE_ID, user("ENTERPRISE"));

            assertThat(response.getLabel()).isEqualTo("示例碳业");
            assertThat(response.getSummary()).containsKeys(
                    "enterpriseName", "industry", "scale", "certStatus");
            assertThat(response.getSummary()).doesNotContainKeys("userId", "creditCode", "contactPerson");
        }

        @Test
        @DisplayName("企业读其他企业抛 2004")
        void enterprise_other_denied() {
            Enterprise other = Enterprise.builder()
                    .userId(99L).enterpriseName("他人企业")
                    .creditCode("91310000TEST99").build();
            other.setId(2L);
            when(enterpriseRepository.findById(2L)).thenReturn(Optional.of(other));

            assertThatThrownBy(() -> service.resolve("p", "ENTERPRISE", 2L, user("ENTERPRISE")))
                    .isInstanceOf(AuthorizationException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(2004);
        }

        @Test
        @DisplayName("审核员读企业主体抛 2004")
        void reviewer_denied() {
            when(enterpriseRepository.findById(3L)).thenReturn(Optional.of(myEnterprise()));

            assertThatThrownBy(() -> service.resolve("p", "ENTERPRISE", 3L, user("REVIEWER")))
                    .isInstanceOf(AuthorizationException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(2004);
        }

        @Test
        @DisplayName("第三方监管读企业主体通过")
        void thirdParty_allowed() {
            when(enterpriseRepository.findById(4L)).thenReturn(Optional.of(myEnterprise()));

            CopilotContextResponse response = service.resolve("p", "ENTERPRISE", 4L, user("THIRD_PARTY"));

            assertThat(response.getEntityType()).isEqualTo("ENTERPRISE");
        }

        @Test
        @DisplayName("企业不存在抛 1002")
        void missingEnterprise_throwsNotFound() {
            when(enterpriseRepository.findById(5L)).thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.resolve("p", "ENTERPRISE", 5L, user("ADMIN")))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getCode())
                    .isEqualTo(1002);
        }
    }

    // ==================== summary 形状 ====================

    @Test
    @DisplayName("每类实体 summary 只含标量，label / statusText 非空")
    void summaries_areScalarOnly() {
        stubMyEnterprise();
        when(carbonReportRepository.findByIdAndDeletedFalse(1L))
                .thenReturn(Optional.of(report(1L, MY_ENTERPRISE_ID, 3)));
        when(enterpriseRepository.findById(MY_ENTERPRISE_ID)).thenReturn(Optional.of(myEnterprise()));
        when(transactionRepository.findById(2L)).thenReturn(Optional.of(trade(2L, MY_USER_ID, 99L)));
        when(auctionOrderRepository.findById(3L)).thenReturn(Optional.of(order(3L, MY_USER_ID)));
        when(carbonNeutralProjectRepository.findById(4L))
                .thenReturn(Optional.of(project(4L, MY_ENTERPRISE_ID, 2, 1)));
        when(tradeAuditRepository.findById(5L)).thenReturn(Optional.of(audit(5L, 2L, 2)));
        when(enterpriseRepository.findById(MY_ENTERPRISE_ID)).thenReturn(Optional.of(myEnterprise()));

        List<CopilotContextResponse> responses = List.of(
                service.resolve("p", "REPORT", 1L, user("ENTERPRISE")),
                service.resolve("p", "TRADE", 2L, user("ENTERPRISE")),
                service.resolve("p", "AUCTION_ORDER", 3L, user("ENTERPRISE")),
                service.resolve("p", "CARBON_NEUTRAL_PROJECT", 4L, user("ENTERPRISE")),
                service.resolve("p", "TRADE_AUDIT", 5L, user("ENTERPRISE")),
                service.resolve("p", "ENTERPRISE", MY_ENTERPRISE_ID, user("ENTERPRISE")));

        for (CopilotContextResponse r : responses) {
            assertThat(r.getLabel()).as("label 非空: " + r.getEntityType()).isNotBlank();
            assertThat(r.getStatusCode()).as("statusCode 非空: " + r.getEntityType()).isNotNull();
            assertThat(r.getSummary()).as("summary 非空: " + r.getEntityType()).isNotEmpty();
            for (Map.Entry<String, Object> entry : r.getSummary().entrySet()) {
                Object value = entry.getValue();
                boolean scalar = value == null
                        || value instanceof String
                        || value instanceof Number
                        || value instanceof Boolean
                        || value instanceof java.time.temporal.Temporal;
                assertThat(scalar)
                        .as(r.getEntityType() + "." + entry.getKey() + " 必须是标量，实际类型 "
                                + (value == null ? "null" : value.getClass().getSimpleName()))
                        .isTrue();
            }
        }
    }
}
