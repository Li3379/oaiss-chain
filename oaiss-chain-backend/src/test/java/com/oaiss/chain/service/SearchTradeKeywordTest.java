package com.oaiss.chain.service;

import com.oaiss.chain.entity.ThirdPartyOrg;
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
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * S6 + G-04 接缝：交易流水关键词检索与匿名化 Oracle 封堵。
 */
class SearchTradeKeywordTest {

    private TransactionRepository transactionRepository;
    private CarbonReportRepository carbonReportRepository;
    private EnterpriseRepository enterpriseRepository;
    private UserRepository userRepository;
    private ThirdPartyOrgRepository thirdPartyOrgRepository;
    private ReportChainRecordRepository reportChainRecordRepository;
    private SearchService searchService;

    @BeforeEach
    void setUp() {
        transactionRepository = mock(TransactionRepository.class);
        carbonReportRepository = mock(CarbonReportRepository.class);
        enterpriseRepository = mock(EnterpriseRepository.class);
        userRepository = mock(UserRepository.class);
        thirdPartyOrgRepository = mock(ThirdPartyOrgRepository.class);
        reportChainRecordRepository = mock(ReportChainRecordRepository.class);
        searchService = new SearchService(
                carbonReportRepository,
                transactionRepository,
                enterpriseRepository,
                userRepository,
                null,
                thirdPartyOrgRepository,
                reportChainRecordRepository);

        when(transactionRepository.searchWithKeywordAndTxHash(
                any(), any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), Pageable.ofSize(10), 0));
        when(transactionRepository.searchWithTradeNoKeyword(
                any(), any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), Pageable.ofSize(10), 0));
        when(transactionRepository.searchWithUserBoundAndTradeNoKeyword(
                any(), any(), any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), Pageable.ofSize(10), 0));
        when(transactionRepository.searchWithUserBoundAndKeyword(
                any(), any(), any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), Pageable.ofSize(10), 0));
        when(transactionRepository.searchWithKeyword(
                any(), any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), Pageable.ofSize(10), 0));
        when(transactionRepository.searchWithUserBound(
                any(), any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), Pageable.ofSize(10), 0));
        when(transactionRepository.search(
                any(), any(), any(), any(), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), Pageable.ofSize(10), 0));
        when(enterpriseRepository.findAll()).thenReturn(List.of());
    }

    @Test
    @DisplayName("G-04：SearchService 仅保留 @RequiredArgsConstructor 唯一 7 参构造器")
    void singleConstructorGuard() {
        assertEquals(1, SearchService.class.getDeclaredConstructors().length);
        assertEquals(7, SearchService.class.getDeclaredConstructors()[0].getParameterCount());
    }

    @Test
    @DisplayName("G-04：未认证路径传入 keyword 仅走 searchWithTradeNoKeyword（封堵匿名 Oracle）")
    void keyword_anonymousUsesTradeNoQuery() {
        searchService.searchTradesWithKeyword(null, "碳能", null, null, null, null, 1, 10);

        verify(transactionRepository).searchWithTradeNoKeyword(
                eq("碳能"), isNull(), isNull(), isNull(), isNull(), any(Pageable.class));
        verify(transactionRepository, never()).searchWithKeyword(
                any(), any(), any(), any(), any(), any(Pageable.class));
        verify(transactionRepository, never()).searchWithKeywordAndTxHash(
                any(), any(), any(), any(), any(), any(Pageable.class));
        verify(transactionRepository, never()).search(
                any(), any(), any(), any(), any(Pageable.class));
    }

    @Test
    @DisplayName("G-04：REVIEWER 传企业名/信用代码/txHash 仅调用 searchWithTradeNoKeyword")
    void keyword_reviewerBlocksEnterpriseAndTxHashOracle() {
        JwtUserDetails reviewer = JwtUserDetails.builder()
                .userId(20L)
                .username("reviewer")
                .roles(List.of("REVIEWER"))
                .enabled(true)
                .build();

        for (String probe : List.of("华能发电", "91110000100000001A", "0xabcdef123456")) {
            searchService.searchTradesWithKeyword(reviewer, probe, null, null, null, null, 1, 10);
            verify(transactionRepository).searchWithTradeNoKeyword(
                    eq(probe), isNull(), isNull(), isNull(), isNull(), any(Pageable.class));
        }

        verify(transactionRepository, never()).searchWithKeyword(
                any(), any(), any(), any(), any(), any(Pageable.class));
        verify(transactionRepository, never()).searchWithKeywordAndTxHash(
                any(), any(), any(), any(), any(), any(Pageable.class));
    }

    @Test
    @DisplayName("未传 keyword 时行为不变（走原查询，避免无谓的 like 开销）")
    void noKeyword_keepsExistingQuery() {
        searchService.searchTradesWithKeyword(null, null, null, null, null, null, 1, 10);

        verify(transactionRepository).searchWithUserBound(
                any(), any(), any(), any(), any(), any(Pageable.class));
        verify(transactionRepository, never()).searchWithTradeNoKeyword(
                any(), any(), any(), any(), any(), any(Pageable.class));
        verify(transactionRepository, never()).searchWithKeywordAndTxHash(
                any(), any(), any(), any(), any(), any(Pageable.class));
    }

    @Test
    @DisplayName("空白 keyword 视为未传（避免 like '%%' 全表扫描）")
    void blankKeyword_treatedAsAbsent() {
        searchService.searchTradesWithKeyword(null, "   ", null, null, null, null, 1, 10);

        verify(transactionRepository).searchWithUserBound(
                any(), any(), any(), any(), any(), any(Pageable.class));
        verify(transactionRepository, never()).searchWithTradeNoKeyword(
                any(), any(), any(), any(), any(), any(Pageable.class));
    }

    @Test
    @DisplayName("G-04：ENTERPRISE 关键词检索强制租户边界且仅走 searchWithUserBoundAndTradeNoKeyword")
    void keyword_enterpriseHonorsTenantBoundaryAndTradeNoOnly() {
        JwtUserDetails enterpriseUser = JwtUserDetails.builder()
                .userId(5L)
                .username("ent")
                .userType(1)
                .roles(List.of("ENTERPRISE"))
                .enabled(true)
                .build();

        searchService.searchTradesWithKeyword(enterpriseUser, "碳能", null, null, null, null, 1, 10);

        verify(transactionRepository).searchWithUserBoundAndTradeNoKeyword(
                eq(5L), eq("碳能"), isNull(), isNull(), isNull(), isNull(), any(Pageable.class));
        verify(transactionRepository, never()).searchWithUserBoundAndKeyword(
                any(), any(), any(), any(), any(), any(), any(Pageable.class));
        verify(transactionRepository, never()).searchWithKeywordAndTxHash(
                any(), any(), any(), any(), any(), any(Pageable.class));
    }

    @Test
    @DisplayName("G-04：ADMIN 与启用态 THIRD_PARTY(status=1) 传 keyword 走 searchWithKeywordAndTxHash")
    void keyword_adminAndActiveThirdPartyUseFullSearchWithTxHash() {
        JwtUserDetails admin = JwtUserDetails.builder()
                .userId(1L).username("admin").roles(List.of("ADMIN")).enabled(true).build();
        JwtUserDetails activeTp = JwtUserDetails.builder()
                .userId(2L).username("tp").roles(List.of("THIRD_PARTY")).enabled(true).build();
        when(thirdPartyOrgRepository.findByUserIdAndDeletedFalse(2L))
                .thenReturn(Optional.of(ThirdPartyOrg.builder().userId(2L).orgName("监管").status(1).build()));

        searchService.searchTradesWithKeyword(admin, "0xhash01", null, null, null, null, 1, 10);
        searchService.searchTradesWithKeyword(activeTp, "91110000", null, null, null, null, 1, 10);

        verify(transactionRepository).searchWithKeywordAndTxHash(
                eq("0xhash01"), isNull(), isNull(), isNull(), isNull(), any(Pageable.class));
        verify(transactionRepository).searchWithKeywordAndTxHash(
                eq("91110000"), isNull(), isNull(), isNull(), isNull(), any(Pageable.class));
    }

    @Test
    @DisplayName("关键词前后空白被裁剪，不参与匹配")
    void keyword_isTrimmed() {
        searchService.searchTradesWithKeyword(null, "  TX-001  ", null, null, null, null, 1, 10);

        verify(transactionRepository).searchWithTradeNoKeyword(
                eq("TX-001"), any(), any(), any(), any(), any(Pageable.class));
    }
}