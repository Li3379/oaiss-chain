package com.oaiss.chain.controller;

import com.oaiss.chain.entity.OperationLog;
import com.oaiss.chain.repository.OperationLogRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 审计检索端点的分支契约。
 *
 * <p>该端点的存在意义是让 179 处 {@code @AuditLog} 写入真正可被消费，
 * 因此测试重点是「四个过滤条件各自命中正确的查询方法」，
 * 而不是「方法能被调用」。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AdminAuditLogEndpointTest {

    @Mock
    private OperationLogRepository operationLogRepository;

    @Mock
    private com.oaiss.chain.repository.UserRepository userRepository;

    @Mock
    private com.oaiss.chain.repository.AccountPermissionListRepository permissionRepository;

    @Mock
    private com.oaiss.chain.service.EnterpriseQualificationService enterpriseQualificationService;

    @Mock
    private com.oaiss.chain.service.ReviewerQualificationService reviewerQualificationService;

    @Mock
    private com.oaiss.chain.service.AdminUserService adminUserService;

    @Mock
    private com.oaiss.chain.service.CreditScoreService creditScoreService;

    @Mock
    private com.oaiss.chain.service.ChainReconciliationService chainReconciliationService;

    @InjectMocks
    private AdminController adminController;

    private Page<OperationLog> emptyPage() {
        return new PageImpl<>(List.of());
    }

    @Test
    @DisplayName("不传任何过滤条件时走未删除全量分页，而不是软删除无感知的 findAll")
    void noFilters_usesSoftDeleteAwareQuery() {
        when(operationLogRepository.findByDeletedFalse(any(Pageable.class))).thenReturn(emptyPage());

        adminController.getAuditLogs(null, null, null, null, 1, 20);

        verify(operationLogRepository).findByDeletedFalse(any(Pageable.class));
        verify(operationLogRepository, org.mockito.Mockito.never()).findAll(any(Pageable.class));
    }

    @Test
    @DisplayName("只传 userId 时按用户过滤")
    void userIdOnly_filtersByUser() {
        when(operationLogRepository.findByUserIdAndDeletedFalse(eq(7L), any(Pageable.class)))
                .thenReturn(emptyPage());

        adminController.getAuditLogs(7L, null, null, null, 1, 20);

        verify(operationLogRepository).findByUserIdAndDeletedFalse(eq(7L), any(Pageable.class));
    }

    @Test
    @DisplayName("只传 module 时按模块过滤")
    void moduleOnly_filtersByModule() {
        when(operationLogRepository.findByModuleAndDeletedFalse(eq("系统管理"), any(Pageable.class)))
                .thenReturn(emptyPage());

        adminController.getAuditLogs(null, "系统管理", null, null, 1, 20);

        verify(operationLogRepository).findByModuleAndDeletedFalse(eq("系统管理"), any(Pageable.class));
    }

    @Test
    @DisplayName("userId + 时间范围时走组合查询")
    void userIdWithRange_usesCombinedQuery() {
        LocalDateTime start = LocalDateTime.of(2026, 11, 1, 0, 0);
        LocalDateTime end = LocalDateTime.of(2026, 11, 30, 23, 59);
        when(operationLogRepository.findByUserIdAndCreatedAtBetween(eq(9L), eq(start), eq(end), any(Pageable.class)))
                .thenReturn(emptyPage());

        adminController.getAuditLogs(9L, null, start, end, 1, 20);

        verify(operationLogRepository).findByUserIdAndCreatedAtBetween(eq(9L), eq(start), eq(end), any(Pageable.class));
    }

    @Test
    @DisplayName("时间范围时按时间窗过滤")
    void rangeOnly_filtersByWindow() {
        LocalDateTime start = LocalDateTime.of(2026, 11, 1, 0, 0);
        LocalDateTime end = LocalDateTime.of(2026, 11, 30, 23, 59);
        when(operationLogRepository.findByCreatedAtBetween(eq(start), eq(end), any(Pageable.class)))
                .thenReturn(emptyPage());

        adminController.getAuditLogs(null, null, start, end, 1, 20);

        verify(operationLogRepository).findByCreatedAtBetween(eq(start), eq(end), any(Pageable.class));
    }

    @Test
    @DisplayName("每页条数被夹到 [1, 200]，防止一次拉全库")
    void pageSizeIsClamped() {
        when(operationLogRepository.findByDeletedFalse(any(Pageable.class))).thenReturn(emptyPage());

        Page<OperationLog> page = adminController.getAuditLogs(null, null, null, null, 1, 99999).getData();

        assertThat(page).isNotNull();
        verify(operationLogRepository).findByDeletedFalse(
                org.mockito.ArgumentMatchers.argThat(p -> p.getPageSize() == 200));
    }

    @Test
    @DisplayName("接口页码从 1 起：page=3 映射到 Spring Data 的第 2 页")
    void apiPageNumberIsOneBased() {
        when(operationLogRepository.findByDeletedFalse(any(Pageable.class))).thenReturn(emptyPage());

        adminController.getAuditLogs(null, null, null, null, 3, 20);

        verify(operationLogRepository).findByDeletedFalse(
                org.mockito.ArgumentMatchers.argThat(p -> p.getPageNumber() == 2 && p.getPageSize() == 20));
    }

    @Test
    @DisplayName("非法页码（0 或负数）夹到第 1 页，而不是抛 PageRequest 异常")
    void invalidPageNumberIsClampedToOne() {
        when(operationLogRepository.findByDeletedFalse(any(Pageable.class))).thenReturn(emptyPage());

        adminController.getAuditLogs(null, null, null, null, 0, 20);

        verify(operationLogRepository).findByDeletedFalse(
                org.mockito.ArgumentMatchers.argThat(p -> p.getPageNumber() == 0));
    }
}
