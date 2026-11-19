package com.oaiss.chain.service;

import com.oaiss.chain.dto.EnterpriseInfoResponse;
import com.oaiss.chain.entity.Enterprise;
import com.oaiss.chain.entity.QuotaAccount;
import com.oaiss.chain.repository.EnterpriseRepository;
import com.oaiss.chain.repository.QuotaAccountRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EnterpriseServiceTest {

    @Mock
    private EnterpriseRepository enterpriseRepository;

    @Mock
    private QuotaAccountRepository quotaAccountRepository;

    @InjectMocks
    private EnterpriseService enterpriseService;

    private Enterprise enterprise;
    private QuotaAccount account;

    @BeforeEach
    void setUp() {
        enterprise = Enterprise.builder()
                .userId(20L)
                .enterpriseName("Carbon Zero Ltd")
                .creditCode("123456789012345678")
                .contactPerson("Old Contact")
                .contactPhone("010-0000")
                .build();
        enterprise.setId(8L);
        enterprise.setDeleted(false);

        // 余额的唯一真相源是 quota_account
        account = QuotaAccount.builder()
                .enterpriseId(8L)
                .total(new BigDecimal("100.00"))
                .used(new BigDecimal("25.50"))
                .tradable(new BigDecimal("74.50"))
                .frozen(BigDecimal.ZERO)
                .build();

        // lenient：多数测试用不到账户（如 updateContact / 缺失路径），避免不必要的 stubbing 报错
        lenient().when(quotaAccountRepository.findByEnterpriseIdAndDeletedFalse(anyLong()))
                .thenReturn(Optional.of(account));
    }

    @Test
    @DisplayName("getEnterpriseInfo returns enterprise for current user")
    void getEnterpriseInfo_returnsEnterprise() {
        when(enterpriseRepository.findByUserIdAndDeletedFalse(20L)).thenReturn(Optional.of(enterprise));

        EnterpriseInfoResponse result = enterpriseService.getEnterpriseInfo(20L);

        // 整对象比对：一次锁定「实体字段投影 + 三个余额从 quota_account 填充」的完整契约
        EnterpriseInfoResponse expected = EnterpriseInfoResponse.builder()
                .id(8L)
                .userId(20L)
                .enterpriseName("Carbon Zero Ltd")
                .creditCode("123456789012345678")
                .contactPerson("Old Contact")
                .contactPhone("010-0000")
                .carbonQuota(new BigDecimal("100.00"))
                .carbonUsed(new BigDecimal("25.50"))
                .carbonTradable(new BigDecimal("74.50"))
                .certStatus(0)
                .build();
        assertEquals(expected, result);
    }

    @Test
    @DisplayName("getEnterpriseInfo throws when enterprise is missing")
    void getEnterpriseInfo_whenMissing_throws() {
        when(enterpriseRepository.findByUserIdAndDeletedFalse(20L)).thenReturn(Optional.empty());

        assertThrows(RuntimeException.class, () -> enterpriseService.getEnterpriseInfo(20L));
    }

    @Test
    @DisplayName("getEnterpriseInfo 透出 enterpriseCategory（D-20-00 / D-20-01）")
    void getEnterpriseInfo_exposesEnterpriseCategory() {
        enterprise.setEnterpriseCategory("POWER_GEN");
        when(enterpriseRepository.findByUserIdAndDeletedFalse(20L)).thenReturn(Optional.of(enterprise));

        EnterpriseInfoResponse result = enterpriseService.getEnterpriseInfo(20L);

        assertEquals("POWER_GEN", result.getEnterpriseCategory(),
                "企业只读响应必须带核算口径，否则前端横幅永远判定为缺值");
    }

    @Test
    @DisplayName("getEnterpriseInfo 未标注类别时返回 null（不是空串）")
    void getEnterpriseInfo_unsetCategory_returnsNull() {
        when(enterpriseRepository.findByUserIdAndDeletedFalse(20L)).thenReturn(Optional.of(enterprise));

        EnterpriseInfoResponse result = enterpriseService.getEnterpriseInfo(20L);

        assertNull(result.getEnterpriseCategory(),
                "null 与 \"\" 在 D-20-00 的双语义里不是一回事，响应必须原样透出 null");
    }

    @Test
    @DisplayName("getQuotaInfo computes remaining and usage rate")
    void getQuotaInfo_computesRemainingAndUsageRate() {
        when(enterpriseRepository.findByUserIdAndDeletedFalse(20L)).thenReturn(Optional.of(enterprise));

        Map<String, Object> result = enterpriseService.getQuotaInfo(20L);

        assertEquals(new BigDecimal("100.00"), result.get("totalQuota"));
        assertEquals(new BigDecimal("25.50"), result.get("usedQuota"));
        assertEquals(new BigDecimal("74.50"), result.get("tradableQuota"));
        assertEquals("Carbon Zero Ltd", result.get("enterpriseName"));
        assertEquals(new BigDecimal("74.50"), result.get("remainingQuota"));
        assertEquals(new BigDecimal("25.50"), result.get("usageRate"));
    }

    @Test
    @DisplayName("getQuotaInfo keeps usage rate at zero when quota is zero")
    void getQuotaInfo_whenQuotaZero_returnsZeroUsageRate() {
        account.setTotal(BigDecimal.ZERO);
        account.setUsed(new BigDecimal("5.00"));
        when(enterpriseRepository.findByUserIdAndDeletedFalse(20L)).thenReturn(Optional.of(enterprise));

        Map<String, Object> result = enterpriseService.getQuotaInfo(20L);

        assertEquals(BigDecimal.ZERO, result.get("usageRate"));
        assertEquals(new BigDecimal("-5.00"), result.get("remainingQuota"));
    }

    @Test
    @DisplayName("updateContact only applies non-blank fields")
    void updateContact_onlyAppliesNonBlankFields() {
        when(enterpriseRepository.findByUserIdAndDeletedFalse(20L)).thenReturn(Optional.of(enterprise));

        enterpriseService.updateContact(20L, "  ", "020-123456");

        assertEquals("Old Contact", enterprise.getContactPerson());
        assertEquals("020-123456", enterprise.getContactPhone());
        verify(enterpriseRepository).save(enterprise);
    }

    @Test
    @DisplayName("getEnterpriseById rejects deleted enterprise")
    void getEnterpriseById_rejectsDeletedEnterprise() {
        enterprise.setDeleted(true);
        when(enterpriseRepository.findById(8L)).thenReturn(Optional.of(enterprise));

        assertThrows(RuntimeException.class, () -> enterpriseService.getEnterpriseById(8L));
    }

    @Test
    @DisplayName("getQuotaInfo throws when enterprise is missing")
    void getQuotaInfo_whenMissing_throws() {
        when(enterpriseRepository.findByUserIdAndDeletedFalse(20L)).thenReturn(Optional.empty());

        assertThrows(RuntimeException.class, () -> enterpriseService.getQuotaInfo(20L));
    }

    @Test
    @DisplayName("getEnterpriseById throws when enterprise not found")
    void getEnterpriseById_whenNotFound_throws() {
        when(enterpriseRepository.findById(99L)).thenReturn(Optional.empty());

        assertThrows(RuntimeException.class, () -> enterpriseService.getEnterpriseById(99L));
    }

    @Test
    @DisplayName("updateContact handles null contactPerson and contactPhone")
    void updateContact_handlesNullValues() {
        when(enterpriseRepository.findByUserIdAndDeletedFalse(20L)).thenReturn(Optional.of(enterprise));

        enterpriseService.updateContact(20L, null, null);

        assertEquals("Old Contact", enterprise.getContactPerson());
        assertEquals("010-0000", enterprise.getContactPhone());
        verify(enterpriseRepository).save(enterprise);
    }

    @Test
    @DisplayName("updateContact applies valid non-blank values")
    void updateContact_appliesValidValues() {
        when(enterpriseRepository.findByUserIdAndDeletedFalse(20L)).thenReturn(Optional.of(enterprise));

        enterpriseService.updateContact(20L, "New Contact", "13800000000");

        assertEquals("New Contact", enterprise.getContactPerson());
        assertEquals("13800000000", enterprise.getContactPhone());
        verify(enterpriseRepository).save(enterprise);
    }
}
