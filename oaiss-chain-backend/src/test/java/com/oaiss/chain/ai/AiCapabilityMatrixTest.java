package com.oaiss.chain.ai;

import com.oaiss.chain.constant.AiCapabilityMatrix;
import com.oaiss.chain.constant.AiCapabilityMatrix.Capability;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AI 能力矩阵契约：角色 → 能力的单一真相源（D-02 / D-05 / REQ-R3-08）。
 *
 * <p>本测试只锁定「能力 → 角色」与「能力 → 端点」两张表，
 * 不读 {@code @PreAuthorize}——方法级注解要到 11-02 才落地，
 * 跨波次断言会让本波变红（反射一致性测试由 11-02 的
 * {@code AiCapabilityAnnotationConsistencyTest} 承担）。</p>
 */
class AiCapabilityMatrixTest {

    private static final Set<String> ALL_FIVE = Set.of(
            "POLICY_QA",
            "REPORT_ANALYSIS",
            "PROCUREMENT_ADVICE",
            "MARKET_FORECAST",
            "ENTERPRISE_INFERENCE");

    @Test
    @DisplayName("矩阵恰好声明 5 个能力，且名字与约定集合一致")
    void capabilities_exactlyFiveWithExpectedNames() {
        assertThat(Capability.values()).hasSize(5);
        assertThat(Arrays.stream(Capability.values()).map(Enum::name).collect(java.util.stream.Collectors.toSet()))
                .isEqualTo(ALL_FIVE);
    }

    @Test
    @DisplayName("POLICY_QA 对四角色全开放（只读知识，不涉及业务数据）")
    void rolesOf_policyQa_allRoles() {
        assertThat(AiCapabilityMatrix.rolesOf(Capability.POLICY_QA))
                .containsExactlyInAnyOrder("ENTERPRISE", "REVIEWER", "THIRD_PARTY", "ADMIN");
    }

    @Test
    @DisplayName("REPORT_ANALYSIS 给企业自查与审核辅助，ADMIN 超管保留（D-05）")
    void rolesOf_reportAnalysis_enterpriseReviewerAdmin() {
        assertThat(AiCapabilityMatrix.rolesOf(Capability.REPORT_ANALYSIS))
                .containsExactlyInAnyOrder("ENTERPRISE", "REVIEWER", "ADMIN");
    }

    @Test
    @DisplayName("PROCUREMENT_ADVICE 归属企业，ADMIN 超管保留（D-05）")
    void rolesOf_procurementAdvice_enterpriseAdmin() {
        assertThat(AiCapabilityMatrix.rolesOf(Capability.PROCUREMENT_ADVICE))
                .containsExactlyInAnyOrder("ENTERPRISE", "ADMIN");
    }

    @Test
    @DisplayName("MARKET_FORECAST 归属企业，ADMIN 超管保留（D-05）")
    void rolesOf_marketForecast_enterpriseAdmin() {
        assertThat(AiCapabilityMatrix.rolesOf(Capability.MARKET_FORECAST))
                .containsExactlyInAnyOrder("ENTERPRISE", "ADMIN");
    }

    @Test
    @DisplayName("ENTERPRISE_INFERENCE 仅监管侧（THIRD_PARTY / ADMIN），企业不得使用（REQ-R3-08）")
    void rolesOf_enterpriseInference_thirdPartyAdmin() {
        assertThat(AiCapabilityMatrix.rolesOf(Capability.ENTERPRISE_INFERENCE))
                .containsExactlyInAnyOrder("THIRD_PARTY", "ADMIN");
    }

    @Test
    @DisplayName("ADMIN 是超管：出现在全部五项能力上（D-05）")
    void admin_isSuperUserAndHoldsEveryCapability() {
        assertThat(AiCapabilityMatrix.isSuperUser("ADMIN")).isTrue();
        assertThat(AiCapabilityMatrix.isSuperUser("ENTERPRISE")).isFalse();

        for (Capability c : Capability.values()) {
            assertThat(AiCapabilityMatrix.rolesOf(c))
                    .as("ADMIN 必须保留能力 %s（D-05 超管全矩阵）", c)
                    .contains("ADMIN");
        }
    }

    @Test
    @DisplayName("每个角色至少拥有一个能力，不存在「有菜单但零能力」的角色")
    void capabilitiesOf_everyRoleHasAtLeastOne() {
        for (String role : AiCapabilityMatrix.ALL_ROLES) {
            assertThat(AiCapabilityMatrix.capabilitiesOf(role))
                    .as("角色 %s 的能力列表不能为空", role)
                    .isNotEmpty();
        }
        assertThat(AiCapabilityMatrix.capabilitiesOf("ADMIN")).hasSize(5);
    }

    @Test
    @DisplayName("未知角色返回空列表而不是抛异常（页面据此渲染空态）")
    void capabilitiesOf_unknownRole_returnsEmptyList() {
        assertThat(AiCapabilityMatrix.capabilitiesOf("NO_SUCH_ROLE")).isEmpty();
        assertThat(AiCapabilityMatrix.capabilitiesOf(null)).isEmpty();
    }

    @Test
    @DisplayName("rolesOf 对 null 能力抛 IllegalArgumentException")
    void rolesOf_null_throws() {
        assertThatThrownBy(() -> AiCapabilityMatrix.rolesOf(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("返回的角色集合与能力列表不可被调用方修改")
    void returnedCollections_areImmutable() {
        Set<String> roles = AiCapabilityMatrix.rolesOf(Capability.POLICY_QA);
        assertThatThrownBy(() -> roles.add("HACKER"))
                .isInstanceOf(UnsupportedOperationException.class);

        List<Capability> caps = AiCapabilityMatrix.capabilitiesOf("ADMIN");
        assertThatThrownBy(() -> caps.add(Capability.POLICY_QA))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("capabilitiesOf 按枚举声明顺序返回")
    void capabilitiesOf_preservesDeclarationOrder() {
        assertThat(AiCapabilityMatrix.capabilitiesOf("ENTERPRISE"))
                .containsExactly(
                        Capability.POLICY_QA,
                        Capability.REPORT_ANALYSIS,
                        Capability.PROCUREMENT_ADVICE,
                        Capability.MARKET_FORECAST);
    }

    @Test
    @DisplayName("ENDPOINTS 覆盖全部 5 个能力，MARKET_FORECAST 指向三个预测方法")
    void endpoints_coversEveryCapability() {
        Map<Capability, List<String>> endpoints = AiCapabilityMatrix.ENDPOINTS;

        assertThat(endpoints.keySet()).containsExactlyInAnyOrder(Capability.values());
        assertThat(endpoints.get(Capability.MARKET_FORECAST)).hasSize(3);
        assertThat(endpoints.get(Capability.MARKET_FORECAST))
                .containsExactlyInAnyOrder(
                        "MarketPredictionController#predictTrend",
                        "MarketPredictionController#predictPrice",
                        "MarketPredictionController#predictSupplyDemand");
    }

    @Test
    @DisplayName("ENDPOINTS 的每个串都能解析到真实的 Controller 方法（只验存在，不读注解）")
    void endpoints_everyReferenceResolves() throws Exception {
        for (Map.Entry<Capability, List<String>> entry : AiCapabilityMatrix.ENDPOINTS.entrySet()) {
            for (String ref : entry.getValue()) {
                String[] parts = ref.split("#");
                assertThat(parts).as("端点串格式必须为 简单类名#方法名: %s", ref).hasSize(2);

                Class<?> controller = Class.forName("com.oaiss.chain.controller." + parts[0]);
                boolean found = Arrays.stream(controller.getDeclaredMethods())
                        .map(Method::getName)
                        .anyMatch(parts[1]::equals);

                assertThat(found)
                        .as("能力 %s 的端点 %s 在 %s 中不存在", entry.getKey(), parts[1], parts[0])
                        .isTrue();
            }
        }
    }
}
