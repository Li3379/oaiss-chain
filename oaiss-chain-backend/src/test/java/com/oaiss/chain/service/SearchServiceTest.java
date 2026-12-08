package com.oaiss.chain.service;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.SearchResponse;
import com.oaiss.chain.entity.CarbonReport;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.ReportChainRecord;
import com.oaiss.chain.entity.ThirdPartyOrg;
import com.oaiss.chain.entity.Transaction;
import com.oaiss.chain.entity.User;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.CarbonReportRepository;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.ReportChainRecordRepository;
import com.oaiss.chain.repository.ThirdPartyOrgRepository;
import com.oaiss.chain.repository.TransactionRepository;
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
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * SearchService 单元测试
 * SearchService Unit Tests
 */
@ExtendWith(MockitoExtension.class)
class SearchServiceTest {

    @Mock
    private CarbonReportRepository carbonReportRepository;

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private EnterpriseRepository enterpriseRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private BlockchainServicePort blockchainService;

    @Mock
    private ThirdPartyOrgRepository thirdPartyOrgRepository;

    @Mock
    private ReportChainRecordRepository reportChainRecordRepository;

    @InjectMocks
    private SearchService searchService;

    private CarbonReport testReport;
    private Transaction testTransaction;

    @BeforeEach
    void setUp() {
        testReport = CarbonReport.builder()
                .reportNo("CR20240101001")
                .enterpriseId(1L)
                .title("Test Carbon Report")
                .accountingPeriod("2024-Q1")
                .totalEmission(new BigDecimal("1000.00"))
                .status(1)
                .build();
        testReport.setId(1L);
        testReport.setCreatedAt(LocalDateTime.now());

        testTransaction = Transaction.builder()
                .tradeNo("TX20240101001")
                .tradeType(1)
                .sellerId(1L)
                .buyerId(2L)
                .quantity(new BigDecimal("100.00"))
                .unitPrice(new BigDecimal("50.00"))
                .totalAmount(new BigDecimal("5000.00"))
                .status(1)
                .build();
        testTransaction.setId(1L);
        testTransaction.setCreatedAt(LocalDateTime.now());
    }

    @Test
    @DisplayName("搜索碳报告成功")
    void testSearchCarbonReportsSuccess() {
        // Given
        Page<CarbonReport> page = new PageImpl<>(Arrays.asList(testReport));
        when(carbonReportRepository.search(eq(null), eq(null), eq("test"), any(Pageable.class)))
                .thenReturn(page);

        // When
        Page<SearchResponse.CarbonReportSummary> result = 
            searchService.searchCarbonReports("test", null, null, 1, 10);

        // Then
        assertNotNull(result);
        assertEquals(1, result.getContent().size());
        assertEquals("CR20240101001", result.getContent().get(0).getReportNo());
    }

    @Test
    @DisplayName("搜索碳报告-返回项补企业名称，按页批量解析（A3：只有 ID 时管理员无从得知填哪个）")
    void testSearchCarbonReportsExposesEnterpriseNameInBatch() {
        // Given：一页里两家企业，名称必须一次批量取回，而不是逐条查（N+1）
        CarbonReport secondReport = CarbonReport.builder()
                .reportNo("CR20240101002")
                .enterpriseId(2L)
                .title("Second Carbon Report")
                .accountingPeriod("2024-Q1")
                .totalEmission(new BigDecimal("2000.00"))
                .status(1)
                .build();
        secondReport.setId(2L);
        when(carbonReportRepository.search(any(), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(Arrays.asList(testReport, secondReport)));
        when(enterpriseRepository.findAllById(any()))
                .thenReturn(Arrays.asList(
                        namedEnterprise(1L, "绿源碳能有限公司"),
                        namedEnterprise(2L, "清风环保科技股份有限公司")));

        // When
        Page<SearchResponse.CarbonReportSummary> result =
                searchService.searchCarbonReports(null, null, null, 1, 10);

        // Then：名称随报告一起返回，前端才能把「企业名」和「企业 ID」并排显示
        assertEquals("绿源碳能有限公司", result.getContent().get(0).getEnterpriseName());
        assertEquals("清风环保科技股份有限公司", result.getContent().get(1).getEnterpriseName());
        assertEquals(1L, result.getContent().get(0).getEnterpriseId());
        verify(enterpriseRepository, times(1)).findAllById(any());
    }

    @Test
    @DisplayName("搜索碳报告-空结果页不触发企业名称查询")
    void testSearchCarbonReportsEmptyPageDoesNotLookUpEnterprises() {
        when(carbonReportRepository.search(any(), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(Collections.emptyList()));

        Page<SearchResponse.CarbonReportSummary> result =
                searchService.searchCarbonReports(null, null, null, 1, 10);

        assertTrue(result.getContent().isEmpty());
        verify(enterpriseRepository, never()).findAllById(any());
    }

    @Test
    @DisplayName("搜索碳报告-无结果")
    void testSearchCarbonReportsEmpty() {
        // Given
        Page<CarbonReport> page = new PageImpl<>(Collections.emptyList());
        when(carbonReportRepository.search(any(), any(), any(), any(Pageable.class)))
                .thenReturn(page);

        // When
        Page<SearchResponse.CarbonReportSummary> result = 
            searchService.searchCarbonReports("nonexistent", null, null, 1, 10);

        // Then
        assertNotNull(result);
        assertTrue(result.getContent().isEmpty());
    }

    @Test
    @DisplayName("搜索交易记录成功")
    void testSearchTradesSuccess() {
        // Given
        Page<Transaction> page = new PageImpl<>(Arrays.asList(testTransaction));
        when(transactionRepository.searchWithUserBound(eq(null), eq(null), eq(null), eq(null), eq(null), any(Pageable.class)))
                .thenReturn(page);

        // When
        Page<SearchResponse.TradeSummary> result = 
            searchService.searchTrades(null, null, null, null, null, 1, 10);

        // Then
        assertNotNull(result);
        assertEquals(1, result.getContent().size());
        assertEquals("TX20240101001", result.getContent().get(0).getTradeNo());
    }

    @Test
    @DisplayName("搜索交易记录-按卖家筛选")
    void testSearchTradesBySeller() {
        // Given
        Page<Transaction> page = new PageImpl<>(Arrays.asList(testTransaction));
        when(transactionRepository.searchWithUserBound(eq(null), eq(1L), eq(null), eq(null), eq(null), any(Pageable.class)))
                .thenReturn(page);

        // When
        Page<SearchResponse.TradeSummary> result = 
            searchService.searchTrades(null, 1L, null, null, null, 1, 10);

        // Then
        assertNotNull(result);
        assertEquals(1, result.getContent().size());
        assertEquals(1L, result.getContent().get(0).getSellerId());
    }

    @Test
    @DisplayName("搜索交易记录-企业用户强制限定参与方租户边界")
    void testSearchTradesEnterpriseUserBound() {
        // Given
        JwtUserDetails entUser = JwtUserDetails.builder()
                .userId(100L)
                .username("enterprise001")
                .roles(List.of("ENTERPRISE"))
                .build();
        Page<Transaction> page = new PageImpl<>(Arrays.asList(testTransaction));
        when(transactionRepository.searchWithUserBound(eq(100L), eq(null), eq(null), eq(null), eq(null), any(Pageable.class)))
                .thenReturn(page);

        // When
        Page<SearchResponse.TradeSummary> result = 
            searchService.searchTrades(entUser, null, null, null, null, 1, 10);

        // Then
        assertNotNull(result);
        assertEquals(1, result.getContent().size());
        verify(transactionRepository).searchWithUserBound(eq(100L), eq(null), eq(null), eq(null), eq(null), any(Pageable.class));
    }

    @Test
    @DisplayName("搜索交易记录-企业用户看到的买卖双方为脱敏别名，同一企业跨记录稳定")
    void testSearchTradesEnterpriseUserMasked() {
        // Given：同一卖方参与两笔交易，卖方显示名必须一致
        Transaction secondTrade = Transaction.builder()
                .tradeNo("TX20240101002")
                .tradeType(2)
                .sellerId(1L)
                .buyerId(3L)
                .quantity(new BigDecimal("10.00"))
                .unitPrice(new BigDecimal("60.00"))
                .totalAmount(new BigDecimal("600.00"))
                .status(2)
                .build();
        secondTrade.setId(2L);

        JwtUserDetails entUser = JwtUserDetails.builder()
                .userId(1L)
                .username("enterprise001")
                .roles(List.of("ENTERPRISE"))
                .build();
        Page<Transaction> page = new PageImpl<>(List.of(testTransaction, secondTrade));
        when(transactionRepository.searchWithUserBound(eq(1L), eq(null), eq(null), eq(null), eq(null), any(Pageable.class)))
                .thenReturn(page);

        // 交易表存用户 ID：1L -> 企业 11L，2L -> 企业 22L，3L -> 企业 33L
        when(enterpriseRepository.findByUserIdInAndDeletedFalse(any()))
                .thenReturn(List.of(enterprise(11L, 1L), enterprise(22L, 2L), enterprise(33L, 3L)));

        // When
        Page<SearchResponse.TradeSummary> result =
            searchService.searchTrades(entUser, null, null, null, null, 1, 10);

        // Then
        List<SearchResponse.TradeSummary> rows = result.getContent();
        assertEquals(2, rows.size());
        for (SearchResponse.TradeSummary row : rows) {
            assertTrue(row.getSellerName().startsWith("匿名企业-"), "企业角色看到真实名称即为越权");
            assertTrue(row.getBuyerName().startsWith("匿名企业-"));
        }
        // 同一企业跨记录必须映射到同一别名
        assertEquals(rows.get(0).getSellerName(), rows.get(1).getSellerName());
        // 同一笔交易内买卖双方别名必然不同
        assertNotEquals(rows.get(0).getSellerName(), rows.get(0).getBuyerName());
        // 不泄露任何真实企业名称
        verifyNoInteractions(userRepository);
    }

    @Test
    @DisplayName("搜索交易记录-审核员同样只看到脱敏别名")
    void testSearchTradesReviewerMasked() {
        JwtUserDetails reviewer = JwtUserDetails.builder()
                .userId(200L)
                .username("reviewer001")
                .roles(List.of("REVIEWER"))
                .build();
        Page<Transaction> page = new PageImpl<>(List.of(testTransaction));
        // 审核员不受租户边界限制，但同样只看脱敏数据
        when(transactionRepository.searchWithUserBound(eq(null), eq(null), eq(null), eq(null), eq(null), any(Pageable.class)))
                .thenReturn(page);
        when(enterpriseRepository.findByUserIdInAndDeletedFalse(any()))
                .thenReturn(List.of(enterprise(11L, 1L), enterprise(22L, 2L)));

        Page<SearchResponse.TradeSummary> result =
            searchService.searchTrades(reviewer, null, null, null, null, 1, 10);

        assertEquals(1, result.getContent().size());
        assertTrue(result.getContent().get(0).getSellerName().startsWith("匿名企业-"));
        assertTrue(result.getContent().get(0).getBuyerName().startsWith("匿名企业-"));
    }

    @Test
    @DisplayName("搜索交易记录-管理员与启用第三方监管可见真实企业名称、信用代码与链上字段")
    void testSearchTradesRegulatorSeesRealNames() {
        Enterprise sellerEnt = enterprise(11L, 1L);
        sellerEnt.setEnterpriseName("华能发电有限公司");
        sellerEnt.setCreditCode("91110000100000001A");
        Enterprise buyerEnt = enterprise(22L, 2L);
        buyerEnt.setEnterpriseName("国网能源有限公司");
        buyerEnt.setCreditCode("91110000200000002B");

        testTransaction.setReportId(88L);
        testTransaction.setBlockchainTxHash("0xabc123def456");
        testTransaction.setChainMark("HISTORICAL_MOCK");

        ThirdPartyOrg activeOrg = ThirdPartyOrg.builder()
                .userId(901L)
                .orgName("绿色认证监管中心")
                .status(1)
                .build();

        for (JwtUserDetails regulator : List.of(
                JwtUserDetails.builder().userId(900L).username("admin").roles(List.of("ADMIN")).build(),
                JwtUserDetails.builder().userId(901L).username("thirdparty001").roles(List.of("THIRD_PARTY")).build())) {

            reset(transactionRepository, enterpriseRepository, userRepository, thirdPartyOrgRepository);
            if (regulator.hasRole("THIRD_PARTY")) {
                when(thirdPartyOrgRepository.findByUserIdAndDeletedFalse(901L))
                        .thenReturn(Optional.of(activeOrg));
            }
            when(transactionRepository.searchWithUserBound(any(), any(), any(), any(), any(), any(Pageable.class)))
                    .thenReturn(new PageImpl<>(List.of(testTransaction)));
            when(enterpriseRepository.findByUserIdInAndDeletedFalse(any()))
                    .thenReturn(List.of(sellerEnt, buyerEnt));

            Page<SearchResponse.TradeSummary> result =
                    searchService.searchTrades(regulator, null, null, null, null, 1, 10);

            assertEquals(1, result.getContent().size());
            SearchResponse.TradeSummary summary = result.getContent().get(0);
            assertEquals("华能发电有限公司", summary.getSellerName());
            assertEquals("国网能源有限公司", summary.getBuyerName());
            assertEquals("91110000100000001A", summary.getSellerCreditCode());
            assertEquals("91110000200000002B", summary.getBuyerCreditCode());
            assertEquals("0xabc123def456", summary.getBlockchainTxHash());
            assertEquals("HISTORICAL_MOCK", summary.getChainMark());
            assertEquals(88L, summary.getReportId());
            verify(enterpriseRepository, times(1)).findByUserIdInAndDeletedFalse(any());
            verifyNoInteractions(userRepository);
        }
    }

    @Test
    @DisplayName("搜索交易记录-穿透角色缺失企业档案或名称空白时回退 User.realName")
    void testSearchTradesRegulatorFallsBackToUserRealName() {
        User buyerUser = new User();
        buyerUser.setId(2L);
        buyerUser.setRealName("国网调度中心");

        Enterprise sellerEnt = enterprise(11L, 1L);
        sellerEnt.setEnterpriseName("华能发电有限公司");
        sellerEnt.setCreditCode("91110000100000001A");

        JwtUserDetails admin = JwtUserDetails.builder()
                .userId(900L).username("admin").roles(List.of("ADMIN")).build();

        when(transactionRepository.searchWithUserBound(any(), any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(testTransaction)));
        when(enterpriseRepository.findByUserIdInAndDeletedFalse(any()))
                .thenReturn(List.of(sellerEnt));
        when(userRepository.findAllById(any()))
                .thenReturn(List.of(buyerUser));

        Page<SearchResponse.TradeSummary> result =
                searchService.searchTrades(admin, null, null, null, null, 1, 10);

        SearchResponse.TradeSummary summary = result.getContent().get(0);
        assertEquals("华能发电有限公司", summary.getSellerName());
        assertEquals("91110000100000001A", summary.getSellerCreditCode());
        assertEquals("国网调度中心", summary.getBuyerName());
        assertNull(summary.getBuyerCreditCode());
    }

    @Test
    @DisplayName("搜索交易记录-无当前用户（内部调用）时按脱敏口径返回，不泄露真实名称")
    void testSearchTradesAnonymousByDefault() {
        Page<Transaction> page = new PageImpl<>(List.of(testTransaction));
        when(transactionRepository.searchWithUserBound(eq(null), eq(null), eq(null), eq(null), eq(null), any(Pageable.class)))
                .thenReturn(page);
        when(enterpriseRepository.findByUserIdInAndDeletedFalse(any()))
                .thenReturn(List.of(enterprise(11L, 1L), enterprise(22L, 2L)));

        Page<SearchResponse.TradeSummary> result = searchService.searchTrades(null, null, null, null, null, 1, 10);

        assertTrue(result.getContent().get(0).getSellerName().startsWith("匿名企业-"));
        verifyNoInteractions(userRepository);
    }

    @Test
    @DisplayName("搜索交易记录-拍卖挂单买方待定时名称为「待定」而非匿名别名")
    void testSearchTradesPendingBuyerName() {
        Transaction auctionOrder = Transaction.builder()
                .tradeNo("TX-AUCTION-001")
                .tradeType(1)
                .sellerId(1L)
                .buyerId(0L)
                .quantity(new BigDecimal("100.00"))
                .unitPrice(new BigDecimal("50.00"))
                .totalAmount(new BigDecimal("5000.00"))
                .status(0)
                .build();
        auctionOrder.setId(9L);

        when(transactionRepository.searchWithUserBound(any(), any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(auctionOrder)));
        when(enterpriseRepository.findByUserIdInAndDeletedFalse(any()))
                .thenReturn(List.of(enterprise(11L, 1L)));

        Page<SearchResponse.TradeSummary> result = searchService.searchTrades(null, null, null, null, null, 1, 10);

        assertEquals("待定", result.getContent().get(0).getBuyerName());
        assertTrue(result.getContent().get(0).getSellerName().startsWith("匿名企业-"));
    }

    private static Enterprise enterprise(Long enterpriseId, Long userId) {
        Enterprise enterprise = new Enterprise();
        enterprise.setId(enterpriseId);
        enterprise.setUserId(userId);
        // 非空信用代码：确保门控若向非穿透角色泄露 creditCode 时 assertNull 必定变红
        enterprise.setCreditCode("91310000ENT" + enterpriseId);
        return enterprise;
    }

    private static Enterprise namedEnterprise(Long enterpriseId, String enterpriseName) {
        Enterprise enterprise = enterprise(enterpriseId, null);
        enterprise.setEnterpriseName(enterpriseName);
        return enterprise;
    }

    @Test
    @DisplayName("搜索碳报告-企业用户未关联企业时抛出权限拒绝异常")
    void testSearchCarbonReportsEnterpriseUserNoEnterprise() {
        JwtUserDetails entUser = JwtUserDetails.builder()
                .userId(100L)
                .username("enterprise001")
                .roles(List.of("ENTERPRISE"))
                .build();
        when(enterpriseRepository.findByUserId(100L)).thenReturn(Optional.empty());

        BusinessException exception = assertThrows(BusinessException.class,
                () -> searchService.searchCarbonReports(entUser, "test", null, null, 1, 10));
        assertEquals(ErrorCode.PERMISSION_DENIED, exception.getCode());
    }

    @Test
    @DisplayName("搜索碳报告-企业用户强制限定为自身企业ID防跨租户窥探")
    void testSearchCarbonReportsEnterpriseUserForcedEnterpriseId() {
        JwtUserDetails entUser = JwtUserDetails.builder()
                .userId(100L)
                .username("enterprise001")
                .roles(List.of("ENTERPRISE"))
                .build();
        Enterprise mockEnterprise = new Enterprise();
        mockEnterprise.setId(88L);
        when(enterpriseRepository.findByUserId(100L)).thenReturn(Optional.of(mockEnterprise));

        Page<CarbonReport> page = new PageImpl<>(Arrays.asList(testReport));
        when(carbonReportRepository.search(eq(88L), eq(null), eq("test"), any(Pageable.class)))
                .thenReturn(page);

        // Even if attacker passes enterpriseId = 999L, targetEnterpriseId is forced to 88L
        Page<SearchResponse.CarbonReportSummary> result = 
            searchService.searchCarbonReports(entUser, "test", 999L, null, 1, 10);

        assertNotNull(result);
        verify(carbonReportRepository).search(eq(88L), eq(null), eq("test"), any(Pageable.class));
    }

    @Test
    @DisplayName("搜索交易记录-无结果")
    void testSearchTradesEmpty() {
        // Given
        Page<Transaction> page = new PageImpl<>(Collections.emptyList());
        when(transactionRepository.searchWithUserBound(any(), any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(page);

        // When
        Page<SearchResponse.TradeSummary> result = 
            searchService.searchTrades(null, null, null, null, null, 1, 10);

        // Then
        assertNotNull(result);
        assertTrue(result.getContent().isEmpty());
    }

    @Test
    @DisplayName("获取市场概览成功")
    void testGetMarketOverviewSuccess() {
        // Given
        when(enterpriseRepository.count()).thenReturn(100L);
        when(carbonReportRepository.count()).thenReturn(500L);
        when(transactionRepository.count()).thenReturn(200L);
        when(transactionRepository.sumTotalQuantity()).thenReturn(new BigDecimal("125000.50"));
        when(transactionRepository.sumTotalAmount()).thenReturn(new BigDecimal("6250025.00"));
        when(carbonReportRepository.sumTotalEmissionByStatusIn(java.util.List.of(3, 5))).thenReturn(new BigDecimal("980000.00"));

        Map<String, Object> conn = Map.of(
                "connected", true,
                "mode", "MOCK",
                "channel", "carbon-channel",
                "chaincode", "carbon-chaincode",
                "peers", 4
        );
        when(blockchainService.checkConnection()).thenReturn(conn);

        // When
        SearchResponse.MarketOverview overview = searchService.getMarketOverview();

        // Then
        assertNotNull(overview);
        assertEquals(100L, overview.getTotalEnterprises());
        assertEquals(500L, overview.getTotalCarbonReports());
        assertEquals(200L, overview.getTotalTransactions());
        assertEquals(new BigDecimal("125000.50"), overview.getTotalTradingVolume());
        assertEquals(new BigDecimal("6250025.00"), overview.getTotalTradeAmount());
        assertEquals(new BigDecimal("980000.00"), overview.getTotalEmissionQuota());
        assertTrue(overview.getChainOnline());
        assertEquals("MOCK", overview.getChainMode());
        assertEquals("ONLINE", overview.getNetworkStatus());
        assertEquals(4, overview.getActiveNodes());
        assertEquals(11, overview.getAvgLatencyMs());
        assertNotNull(overview.getQueryTime());
    }

    @Test
    @DisplayName("获取市场概览-零数据")
    void testGetMarketOverviewZeroData() {
        // Given
        when(enterpriseRepository.count()).thenReturn(0L);
        when(carbonReportRepository.count()).thenReturn(0L);
        when(transactionRepository.count()).thenReturn(0L);
        when(transactionRepository.sumTotalQuantity()).thenReturn(null);
        when(transactionRepository.sumTotalAmount()).thenReturn(null);
        when(carbonReportRepository.sumTotalEmissionByStatusIn(java.util.List.of(3, 5))).thenReturn(null);
        when(blockchainService.checkConnection()).thenReturn(null);

        // When
        SearchResponse.MarketOverview overview = searchService.getMarketOverview();

        // Then
        assertNotNull(overview);
        assertEquals(0L, overview.getTotalEnterprises());
        assertEquals(0L, overview.getTotalCarbonReports());
        assertEquals(0L, overview.getTotalTransactions());
        assertEquals(BigDecimal.ZERO, overview.getTotalTradingVolume());
        assertEquals(BigDecimal.ZERO, overview.getTotalTradeAmount());
        assertEquals(BigDecimal.ZERO, overview.getTotalEmissionQuota());
    }

    // ==================== G-04 守卫测试 ====================

    @Test
    @DisplayName("G-04：searchCarbonReports 空白 keyword 转为 null，防止 LIKE '%%' 与空白误过滤")
    void testSearchCarbonReportsBlankKeywordNormalizedToNull() {
        when(carbonReportRepository.search(eq(null), eq(null), isNull(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(testReport)));

        Page<SearchResponse.CarbonReportSummary> result =
                searchService.searchCarbonReports(null, "   ", null, null, 1, 10);

        assertEquals(1, result.getContent().size());
        verify(carbonReportRepository).search(eq(null), eq(null), isNull(), any(Pageable.class));
        verify(carbonReportRepository, never()).searchIncludingTxHash(any(), any(), any(), any());
    }

    @Test
    @DisplayName("G-04：碳报告检索仅 ADMIN 与启用 THIRD_PARTY 可见信用代码与链上字段，非穿透角色强制置 null")
    void testSearchCarbonReportsRoleGatingForChainAndCreditCode() {
        testReport.setBlockchainTxHash("0xreportHash123");
        testReport.setOnChainAt(LocalDateTime.of(2026, 6, 1, 12, 0));
        testReport.setChainMark("HISTORICAL_MOCK");

        Enterprise ent = namedEnterprise(1L, "绿源碳能有限公司");
        ent.setCreditCode("91310000123456789X");

        // 1. ADMIN 穿透：走 searchIncludingTxHash 且填充 creditCode / blockchainTxHash / onChainAt / chainMark
        JwtUserDetails admin = JwtUserDetails.builder().userId(10L).username("admin").roles(List.of("ADMIN")).build();
        when(carbonReportRepository.searchIncludingTxHash(eq(null), eq(null), eq("0x"), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(testReport)));
        when(enterpriseRepository.findAllById(any())).thenReturn(List.of(ent));

        SearchResponse.CarbonReportSummary adminRow =
                searchService.searchCarbonReports(admin, " 0x ", null, null, 1, 10).getContent().get(0);
        assertEquals("91310000123456789X", adminRow.getCreditCode());
        assertEquals("0xreportHash123", adminRow.getBlockchainTxHash());
        assertNotNull(adminRow.getOnChainAt());
        assertEquals("HISTORICAL_MOCK", adminRow.getChainMark());

        // 2. REVIEWER 非穿透：走 search，四项敏感字段均为 null
        JwtUserDetails reviewer = JwtUserDetails.builder().userId(20L).username("rev").roles(List.of("REVIEWER")).build();
        when(carbonReportRepository.search(eq(null), eq(null), eq("0x"), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(testReport)));

        SearchResponse.CarbonReportSummary revRow =
                searchService.searchCarbonReports(reviewer, "0x", null, null, 1, 10).getContent().get(0);
        assertNull(revRow.getCreditCode());
        assertNull(revRow.getBlockchainTxHash());
        assertNull(revRow.getOnChainAt());
        assertNull(revRow.getChainMark());

        // 3. 未关联机构的 THIRD_PARTY Fail-Closed：不得穿透
        JwtUserDetails unlinkedTp = JwtUserDetails.builder().userId(30L).username("tp_orphan").roles(List.of("THIRD_PARTY")).build();
        when(thirdPartyOrgRepository.findByUserIdAndDeletedFalse(30L)).thenReturn(Optional.empty());

        SearchResponse.CarbonReportSummary orphanRow =
                searchService.searchCarbonReports(unlinkedTp, "0x", null, null, 1, 10).getContent().get(0);
        assertNull(orphanRow.getCreditCode());
        assertNull(orphanRow.getBlockchainTxHash());

        // 4. 启用态 THIRD_PARTY (status=1)：允许穿透，走 searchIncludingTxHash 并看见信用代码与链上字段
        JwtUserDetails activeTp = JwtUserDetails.builder().userId(31L).username("tp_active").roles(List.of("THIRD_PARTY")).build();
        when(thirdPartyOrgRepository.findByUserIdAndDeletedFalse(31L))
                .thenReturn(Optional.of(ThirdPartyOrg.builder().userId(31L).orgName("合规核查").status(1).build()));

        SearchResponse.CarbonReportSummary tpRow =
                searchService.searchCarbonReports(activeTp, "0x", null, null, 1, 10).getContent().get(0);
        assertEquals("91310000123456789X", tpRow.getCreditCode());
        assertEquals("0xreportHash123", tpRow.getBlockchainTxHash());
        assertNotNull(tpRow.getOnChainAt());
        assertEquals("HISTORICAL_MOCK", tpRow.getChainMark());

        // 5. ENTERPRISE 非穿透（即使本企业报告有非空 creditCode/链上字段）：限定本企业且全部敏感链/信用代码置 null
        JwtUserDetails entUser = JwtUserDetails.builder().userId(40L).username("ent40").roles(List.of("ENTERPRISE")).build();
        when(enterpriseRepository.findByUserId(40L)).thenReturn(Optional.of(ent));
        when(carbonReportRepository.search(eq(1L), eq(null), eq("0x"), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(testReport)));

        SearchResponse.CarbonReportSummary entRow =
                searchService.searchCarbonReports(entUser, "0x", 999L, null, 1, 10).getContent().get(0);
        assertNull(entRow.getCreditCode());
        assertNull(entRow.getBlockchainTxHash());
        assertNull(entRow.getOnChainAt());
        assertNull(entRow.getChainMark());
    }

    @Test
    @DisplayName("G-04：停用第三方监管（status==0）在搜索与链详情/口径全链路统一抛 403 PERMISSION_DENIED")
    void testDeactivatedThirdPartyDeniedEverywhere() {
        JwtUserDetails disabledTp = JwtUserDetails.builder()
                .userId(902L).username("tp_disabled").roles(List.of("THIRD_PARTY")).build();
        ThirdPartyOrg disabledOrg = ThirdPartyOrg.builder()
                .userId(902L).orgName("停用机构").status(0).build();
        when(thirdPartyOrgRepository.findByUserIdAndDeletedFalse(902L))
                .thenReturn(Optional.of(disabledOrg));

        BusinessException ex1 = assertThrows(BusinessException.class,
                () -> searchService.searchCarbonReports(disabledTp, null, null, null, 1, 10));
        assertEquals(ErrorCode.PERMISSION_DENIED, ex1.getCode());

        BusinessException ex2 = assertThrows(BusinessException.class,
                () -> searchService.searchTradesWithKeyword(disabledTp, "TX", null, null, null, null, 1, 10));
        assertEquals(ErrorCode.PERMISSION_DENIED, ex2.getCode());

        BusinessException ex3 = assertThrows(BusinessException.class,
                () -> searchService.enrichChainTxWithDbRef(disabledTp, Map.of("txHash", "0x1")));
        assertEquals(ErrorCode.PERMISSION_DENIED, ex3.getCode());

        BusinessException ex4 = assertThrows(BusinessException.class,
                () -> searchService.getChainLedgerSummary(disabledTp));
        assertEquals(ErrorCode.PERMISSION_DENIED, ex4.getCode());

        verifyNoInteractions(carbonReportRepository, transactionRepository);
    }

    @Test
    @DisplayName("G-04：ENTERPRISE 买方检索含卖方 reportId 的交易时，非本企业 reportId 裁剪为 null")
    void testSearchTradesEnterpriseTrimsForeignReportId() {
        JwtUserDetails buyerUser = JwtUserDetails.builder()
                .userId(2L).username("buyer_ent").roles(List.of("ENTERPRISE")).build();

        Transaction foreignReportTrade = Transaction.builder()
                .tradeNo("TX-FOREIGN")
                .tradeType(2)
                .sellerId(1L)
                .buyerId(2L)
                .reportId(101L)
                .quantity(new BigDecimal("10"))
                .unitPrice(new BigDecimal("50"))
                .totalAmount(new BigDecimal("500"))
                .blockchainTxHash("0xsecretTradeHash")
                .chainMark("HISTORICAL_MOCK")
                .status(2)
                .build();
        foreignReportTrade.setId(10L);

        Transaction ownReportTrade = Transaction.builder()
                .tradeNo("TX-OWN")
                .tradeType(2)
                .sellerId(2L)
                .buyerId(3L)
                .reportId(102L)
                .quantity(new BigDecimal("20"))
                .unitPrice(new BigDecimal("50"))
                .totalAmount(new BigDecimal("1000"))
                .status(2)
                .build();
        ownReportTrade.setId(11L);

        Enterprise buyerEnt = enterprise(22L, 2L);
        CarbonReport sellerReport = CarbonReport.builder().enterpriseId(11L).reportNo("CR-101").build();
        sellerReport.setId(101L);
        CarbonReport ownReport = CarbonReport.builder().enterpriseId(22L).reportNo("CR-102").build();
        ownReport.setId(102L);

        when(transactionRepository.searchWithUserBound(eq(2L), any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(foreignReportTrade, ownReportTrade)));
        when(enterpriseRepository.findByUserIdInAndDeletedFalse(any()))
                .thenReturn(List.of(enterprise(11L, 1L), buyerEnt, enterprise(33L, 3L)));
        when(enterpriseRepository.findByUserIdAndDeletedFalse(2L))
                .thenReturn(Optional.of(buyerEnt));
        when(carbonReportRepository.findAllById(any()))
                .thenReturn(List.of(sellerReport, ownReport));

        Page<SearchResponse.TradeSummary> page =
                searchService.searchTrades(buyerUser, null, null, null, null, 1, 10);

        List<SearchResponse.TradeSummary> rows = page.getContent();
        assertEquals(2, rows.size());
        assertNull(rows.get(0).getReportId(), "买方不得看见卖方碳报告 ID");
        assertNull(rows.get(0).getBlockchainTxHash());
        assertNull(rows.get(0).getChainMark());
        assertNull(rows.get(0).getSellerCreditCode());
        assertNull(rows.get(0).getBuyerCreditCode());
        assertEquals(102L, rows.get(1).getReportId(), "本企业自有报告 ID 应保留");
    }

    @Test
    @DisplayName("G-04：REVIEWER 保留 TradeSummary.reportId 且敏感链字段/信用代码为 null，匿名调用置 reportId=null")
    void testSearchTradesReviewerAndAnonymousReportIdVisibility() {
        testTransaction.setReportId(77L);
        testTransaction.setBlockchainTxHash("0xtx77");

        JwtUserDetails reviewer = JwtUserDetails.builder()
                .userId(200L).username("rev").roles(List.of("REVIEWER")).build();
        when(transactionRepository.searchWithUserBound(eq(null), any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(testTransaction)));
        when(enterpriseRepository.findByUserIdInAndDeletedFalse(any()))
                .thenReturn(List.of(enterprise(11L, 1L), enterprise(22L, 2L)));

        SearchResponse.TradeSummary revRow =
                searchService.searchTrades(reviewer, null, null, null, null, 1, 10).getContent().get(0);
        assertEquals(77L, revRow.getReportId());
        assertNull(revRow.getBlockchainTxHash());
        assertNull(revRow.getSellerCreditCode());

        SearchResponse.TradeSummary anonRow =
                searchService.searchTrades(null, null, null, null, null, 1, 10).getContent().get(0);
        assertNull(anonRow.getReportId());
    }

    @Test
    @DisplayName("G-04：enrichChainTxWithDbRef 优先查 ReportChainRecord，未命中回退未删业务表，绝不返回已删除行")
    @SuppressWarnings("unchecked")
    void testEnrichChainTxWithDbRefPriorityFallbackAndDeletedIsolation() {
        JwtUserDetails admin = JwtUserDetails.builder().userId(1L).username("admin").roles(List.of("ADMIN")).build();

        // 1) CHAIN_RECORD 命中且哈希一致
        ReportChainRecord chainRec = ReportChainRecord.builder()
                .entityType(ReportChainRecord.ENTITY_TYPE_REPORT)
                .entityId(1L)
                .txHash("0xtx_ok")
                .build();
        testReport.setBlockchainTxHash("0xtx_ok");
        testReport.setStatus(5);
        when(reportChainRecordRepository.findByTxHashAndDeletedFalse("0xtx_ok"))
                .thenReturn(Optional.of(chainRec));
        when(carbonReportRepository.findByIdAndDeletedFalse(1L))
                .thenReturn(Optional.of(testReport));

        Map<String, Object> out1 = searchService.enrichChainTxWithDbRef(admin, Map.of(
                "txHash", "0xtx_ok",
                "businessType", "REPORT",
                "businessNo", "CR20240101001"
        ));
        Map<String, Object> ref1 = (Map<String, Object>) out1.get("businessRef");
        assertEquals("CHAIN_RECORD", ref1.get("source"));
        assertEquals(true, ref1.get("dbFound"));
        assertEquals(true, ref1.get("dbCurrentTxHashMatches"));
        assertEquals(1L, ref1.get("entityId"));
        assertEquals(5, ref1.get("dbStatus"));

        // 2) CHAIN_RECORD 未命中 -> 回退 TRADE 业务表（数字 ledgerKey）且库中哈希已变更 -> matches=false
        testTransaction.setBlockchainTxHash("0xnewer_hash");
        testTransaction.setStatus(2);
        when(reportChainRecordRepository.findByTxHashAndDeletedFalse("0xtx_old"))
                .thenReturn(Optional.empty());
        when(transactionRepository.findByTradeNoAndDeletedFalse("1"))
                .thenReturn(Optional.empty());
        when(transactionRepository.findByIdAndDeletedFalse(1L))
                .thenReturn(Optional.of(testTransaction));

        Map<String, Object> out2 = searchService.enrichChainTxWithDbRef(admin, Map.of(
                "txHash", "0xtx_old",
                "businessType", "TRADE",
                "businessNo", "1",
                "ledgerKey", "1"
        ));
        Map<String, Object> ref2 = (Map<String, Object>) out2.get("businessRef");
        assertEquals("BUSINESS_TABLE", ref2.get("source"));
        assertEquals("TRADE", ref2.get("entityType"));
        assertEquals("TX20240101001", ref2.get("businessNo"));
        assertEquals(true, ref2.get("dbFound"));
        assertEquals(false, ref2.get("dbCurrentTxHashMatches"));

        // 3) 软删除或无匹配（含数字 ledgerKey 回退）-> 只查 findByIdAndDeletedFalse，绝不调用 findById
        when(reportChainRecordRepository.findByTxHashAndDeletedFalse("0xtx_deleted"))
                .thenReturn(Optional.empty());
        when(carbonReportRepository.findByReportNoAndDeletedFalse("CR-DELETED"))
                .thenReturn(Optional.empty());
        when(carbonReportRepository.findByIdAndDeletedFalse(999L))
                .thenReturn(Optional.empty());

        Map<String, Object> out3 = searchService.enrichChainTxWithDbRef(admin, Map.of(
                "txHash", "0xtx_deleted",
                "businessType", "REPORT",
                "businessNo", "CR-DELETED",
                "ledgerKey", "999"
        ));
        Map<String, Object> ref3 = (Map<String, Object>) out3.get("businessRef");
        assertEquals("NONE", ref3.get("source"));
        assertEquals(false, ref3.get("dbFound"));
        assertEquals(false, ref3.get("dbCurrentTxHashMatches"));
        verify(carbonReportRepository).findByIdAndDeletedFalse(999L);

        when(reportChainRecordRepository.findByTxHashAndDeletedFalse("0xtx_trade_deleted"))
                .thenReturn(Optional.empty());
        when(transactionRepository.findByTradeNoAndDeletedFalse("TX-DELETED"))
                .thenReturn(Optional.empty());
        when(transactionRepository.findByIdAndDeletedFalse(888L))
                .thenReturn(Optional.empty());

        Map<String, Object> out4 = searchService.enrichChainTxWithDbRef(admin, Map.of(
                "txHash", "0xtx_trade_deleted",
                "businessType", "TRADE",
                "businessNo", "TX-DELETED",
                "ledgerKey", "888"
        ));
        Map<String, Object> ref4 = (Map<String, Object>) out4.get("businessRef");
        assertEquals("NONE", ref4.get("source"));
        assertEquals(false, ref4.get("dbFound"));
        verify(transactionRepository).findByIdAndDeletedFalse(888L);
        verify(carbonReportRepository, never()).findById(any());
        verify(transactionRepository, never()).findById(any());
    }

    @Test
    @DisplayName("G-04：getChainLedgerSummary 汇总 17 项口径并在 Mock 模式保留链计数为 null 不伪造 0")
    void testGetChainLedgerSummaryFabricAndMock() {
        JwtUserDetails admin = JwtUserDetails.builder().userId(1L).username("admin").roles(List.of("ADMIN")).build();

        when(carbonReportRepository.countByDeletedFalse()).thenReturn(19L);
        when(carbonReportRepository.countByBlockchainTxHashIsNotNullAndDeletedFalse()).thenReturn(12L);
        when(carbonReportRepository.countByStatusAndDeletedFalse(3)).thenReturn(2L);
        when(transactionRepository.countByDeletedFalse()).thenReturn(27L);
        when(transactionRepository.countByStatusAndDeletedFalse(2)).thenReturn(8L);
        when(transactionRepository.countByBlockchainTxHashIsNotNullAndDeletedFalse()).thenReturn(8L);
        when(transactionRepository.countByStatusAndDeletedFalse(0)).thenReturn(16L);
        when(transactionRepository.countByStatusAndDeletedFalse(3)).thenReturn(3L);

        // Fabric 模式
        when(blockchainService.isMockMode()).thenReturn(false);
        when(blockchainService.getChainLedgerCounts()).thenReturn(Map.of(
                "isMockMode", false,
                "channel", "mychannel",
                "chainBlocksTotal", 56L,
                "chainTxsTotal", 64L,
                "chainTxsValid", 57L,
                "chainTxsInvalid", 7L,
                "chainReportTxsValid", 33L,
                "chainTradeTxsValid", 15L,
                "chainFunctionCounts", Map.of("CreateCarbonReportV2", 34L, "CreateTradeRecord", 21L)
        ));

        Map<String, Object> fabricSummary = searchService.getChainLedgerSummary(admin);
        assertEquals(false, fabricSummary.get("isMockMode"));
        assertEquals("mychannel", fabricSummary.get("channel"));
        assertEquals(56L, fabricSummary.get("chainBlocksTotal"));
        assertEquals(64L, fabricSummary.get("chainTxsTotal"));
        assertEquals(19L, fabricSummary.get("dbReportsTotal"));
        assertEquals(27L, fabricSummary.get("dbTradesTotal"));
        assertEquals(8L, fabricSummary.get("dbTradesCompleted"));
        assertEquals(16L, fabricSummary.get("dbTradesPending"));
        assertEquals(3L, fabricSummary.get("dbTradesCancelled"));

        // Mock 模式：链计数不得伪造为 0
        when(blockchainService.isMockMode()).thenReturn(true);
        when(blockchainService.getChainLedgerCounts()).thenReturn(Map.of(
                "isMockMode", true,
                "channel", "carbon-channel"
        ));

        Map<String, Object> mockSummary = searchService.getChainLedgerSummary(admin);
        assertEquals(true, mockSummary.get("isMockMode"));
        assertEquals("carbon-channel", mockSummary.get("channel"));
        assertNull(mockSummary.get("chainBlocksTotal"));
        assertNull(mockSummary.get("chainTxsTotal"));
        assertNull(mockSummary.get("chainFunctionCounts"));
        assertEquals(19L, mockSummary.get("dbReportsTotal"));
    }
}
