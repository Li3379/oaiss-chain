"""
Integration tests for External Billing LLM (Alibaba Cloud Bailian / Qwen-Plus).
Verifies live connectivity, schema adherence, response generation, and graceful degradation.
"""

import pytest

from app.config import settings
from app.schemas.copilot import (
    ProcurementAdviceRequest,
    ReportAnalysisRequest,
)
from app.services.copilot_service import CopilotService

# 未配置 LLM_API_KEY 时，本模块里「需要已配置外部大模型」的用例一律 skip：
#   - 不联网，不把 CI/默认门禁拖红；
#   - test_external_llm_status 会直接断言 llm_configured/external_llm_configured 为 True，
#     没有 key 时它必然失败（这正是 2026-11-28 全量基线里它一进 CI 就红的原因）。
#
# 刻意**不用**模块级 pytestmark：容灾降级用例（invalid endpoint）不依赖 key，
# 模块级 skip 会把它一起吞掉，等于用「跳过」换「变绿」。
requires_llm_key = pytest.mark.skipif(
    not settings.llm_api_key,
    reason="LLM_API_KEY 未配置：不联网、不计入默认门禁",
)


@requires_llm_key
def test_external_llm_status():
    """Verify that CopilotService detects external LLM configuration."""
    service = CopilotService()
    status = service.get_model_status()
    assert status["status"] == "ok"
    assert status["llm_configured"] is True
    assert status["external_llm_configured"] is True
    assert status["provider"] == "external_billing_llm"
    assert any(
        m in str(status["active_model"]).lower() for m in ["deepseek", "qwen", "flash"]
    )
    assert any(
        b in str(status["api_base"]).lower()
        for b in ["deepseek", "aliyun", "dashscope", "openai"]
    )


@requires_llm_key
def test_external_llm_live_report_analysis():
    """Verify live external LLM call for carbon report diagnosis."""
    if not settings.llm_api_key:
        pytest.skip("LLM_API_KEY not configured, skipping live LLM test")

    service = CopilotService()
    req = ReportAnalysisRequest(
        report_id=2026,
        enterprise_name="外网大模型集成验证企业",
        accounting_period="2026-Q4",
        total_emission=12500.0,
        scope1_emission=8500.0,
        scope2_emission=4000.0,
        desulf_emission=150.0,
    )
    res = service.generate_report_analysis(req)

    assert res.report_id == 2026
    assert res.insufficient_data is False
    assert len(res.summary) >= 10
    assert len(res.key_findings) >= 1
    assert len(res.reduction_suggestions) >= 1
    assert len(res.analysis_hash) == 64
    assert res.model_used == settings.llm_model


@requires_llm_key
def test_external_llm_live_procurement_advice():
    """Verify live external LLM call for procurement and compliance advice."""
    if not settings.llm_api_key:
        pytest.skip("LLM_API_KEY not configured, skipping live LLM test")

    service = CopilotService()
    req = ProcurementAdviceRequest(
        enterprise_id=888,
        enterprise_name="外网大模型采买测试企业",
        current_emission=18000.0,
        current_quota=10000.0,
        current_market_price=62.5,
    )
    res = service.get_procurement_advice(req)

    assert res.shortfall_tons == 8000.0
    assert res.risk_level == "HIGH"
    assert res.estimated_cost == 500000.0
    assert len(res.advice) > 20
    assert len(res.action_items) >= 1
    assert res.model_used == settings.llm_model


def test_external_llm_fallback_on_invalid_endpoint(monkeypatch):
    """Verify graceful fallback to GB/T 32150 rule engine when external LLM is unreachable."""
    service = CopilotService()
    # 模拟外部大模型地址不可用
    service.api_base = "https://invalid-non-existent-llm-host.example.com/v1"
    service.timeout = 2.0  # 快速超时

    req = ProcurementAdviceRequest(
        enterprise_id=888,
        enterprise_name="容灾降级测试企业",
        current_emission=12000.0,
        current_quota=10000.0,
        current_market_price=60.0,
    )
    res = service.get_procurement_advice(req)

    assert res.shortfall_tons == 2000.0
    assert res.risk_level in ["MEDIUM", "HIGH"]
    assert res.estimated_cost == 120000.0
    assert len(res.action_items) > 0
    # 标注降级为内置规则引擎
    assert "DualCarbon-Optimizer" in res.model_used or "rule-engine" in res.model_used
