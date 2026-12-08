"""
Tests for AI Dual-Carbon Copilot service and endpoints.
"""

from fastapi.testclient import TestClient

from app.config import settings
from app.main import app
from app.schemas.copilot import (
    PolicyQARequest,
    ProcurementAdviceRequest,
    ReportAnalysisRequest,
)
from app.services.copilot_service import CopilotService

client = TestClient(app)
AUTH_HEADERS = {"X-ML-Service-Secret": settings.ml_service_secret}


def test_report_analysis_missing_scope_fields_falls_back_without_crash():
    """RV-04 守卫：分项缺失时规则引擎兜底不得抛错，也不得产出自相矛盾的散文。

    历史两次缺陷：
      ① 默认值 0.0 把「未提供」当成「确实是 0」，模型渲染出「范围一 0.00 (0.0%)」——
         编造事实（已改为 None）。
      ② 改 None 后兜底仍算 max(s1, s2)/格式化 None →
         `TypeError: '>' not supported between instances of 'NoneType' and 'NoneType'`。
    因此这里强制 LLM 不可用、分项全缺，断言：不抛错 + 不出现「未提供%」这类填空痕迹 +
    明确告知边界不完整且不做排放源排序。
    """
    service = CopilotService()

    # 强制走规则引擎兜底：LLM 可用与否都不影响本用例要测的分支
    service._call_llm_if_available = lambda *a, **kw: ("", "builtin-rule-engine")

    req = ReportAnalysisRequest(
        report_id=181,
        enterprise_name="绿色能源科技有限公司",
        accounting_period="2026-Q4",
        total_emission=1000.0,  # 只有总量，三个分项全部省略
    )
    res = service.generate_report_analysis(req)

    text = res.summary + "\n" + "\n".join(res.key_findings)
    assert "未提供%" not in text, f"不得把缺失值填成「未提供%」：{text}"
    assert "无法判定（" not in text or "结构占比无法判定" in text, (
        f"不得声称任何排放源占比：{text}"
    )
    assert "边界不完整" in text, f"应明确告知边界不完整：{text}"
    assert len(res.key_findings) >= 2


def test_report_analysis_parsed_fallback_missing_scope_does_not_claim_both_filed():
    """RV-04 守卫（第二处）：LLM 可用但解析出的 findings 不足 2 条时，
    分项缺失也不得写「均已填报」或「无法判定（…）」这类自相矛盾/假陈述。

    历史缺陷：同一条兜底在 s1/s2 为 None 时输出
    「主要排放源锁定为 无法判定（范围一 / 范围二至少一项未提供）（占比 未提供%）」
    与「范围一 未提供 吨与范围二 未提供 吨**均已填报**」——后者直接与本事实相反。
    """
    service = CopilotService()
    # LLM「可用」但输出过于简陋，解析后 findings < 2 → 进入解析兜底分支
    service._call_llm_if_available = lambda *a, **kw: (
        "一、执行概要\n本期排放总体平稳。",
        "fake-model",
    )

    req = ReportAnalysisRequest(
        report_id=182,
        enterprise_name="绿色能源科技有限公司",
        accounting_period="2026-Q4",
        total_emission=1000.0,
    )
    res = service.generate_report_analysis(req)

    text = res.summary + "\n" + "\n".join(res.key_findings)
    assert "均已填报" not in text, f"分项缺失时不得声称「均已填报」：{text}"
    assert "无法判定（" not in text, f"不得把「无法判定（…）」当排放源名：{text}"
    assert "边界不完整" in text, f"应明确告知边界不完整：{text}"


def test_report_analysis_single_side_missing_uses_boundary_branch():
    """RV-04 守卫（第三处）：只给一侧分项（范围二）时也走「边界不完整」分支。

    前两条守卫都覆盖「三分项全缺」。单侧缺失命中同一条 `s1 is None or s2 is None`
    判断，但没有独立用例——若有人把条件写成 `s1 is None and s2 is None`，
    单侧缺失就会漏进完整分支，重新声称「主要排放源」并给出错误占比。
    """
    service = CopilotService()
    service._call_llm_if_available = lambda *a, **kw: ("", "builtin-rule-engine")

    req = ReportAnalysisRequest(
        report_id=183,
        enterprise_name="绿色能源科技有限公司",
        accounting_period="2026-Q4",
        total_emission=1000.0,
        scope2_emission=700.0,  # 只给范围二，范围一缺失
    )
    res = service.generate_report_analysis(req)

    text = res.summary + "\n" + "\n".join(res.key_findings)
    assert "边界不完整" in text, f"单侧缺失也必须走边界不完整分支：{text}"
    assert "为占比最高的排放源" not in text, f"不得声称排放源：{text}"
    assert "未提供 吨" not in text, f"缺失值不得写成「未提供 吨」：{text}"


def test_copilot_service_report_analysis():
    """Verify report analysis generation, key findings, and SHA-256 hash calculation."""
    service = CopilotService()
    req = ReportAnalysisRequest(
        report_id=180,
        enterprise_name="绿色能源科技有限公司",
        accounting_period="2026-Q4",
        total_emission=370.5,
        scope1_emission=250.5,
        scope2_emission=120.0,
        desulf_emission=22.0,
    )
    res = service.generate_report_analysis(req)

    assert res.report_id == 180
    assert len(res.summary) > 20
    assert len(res.key_findings) >= 2
    assert len(res.reduction_suggestions) >= 2
    assert len(res.analysis_hash) == 64  # SHA-256 hex length
    assert "tCO" in res.full_text


def test_copilot_service_report_analysis_insufficient_data():
    """排放量缺失时必须如实返回「数据不足」，不得编造任何数值充当模型结论。"""
    service = CopilotService()
    req = ReportAnalysisRequest(
        report_id=999,
        enterprise_name="无数据企业",
        accounting_period="2026-Q4",
        total_emission=0.0,
    )
    res = service.generate_report_analysis(req)

    assert res.insufficient_data is True
    assert res.insufficient_data_reason
    assert "数据不足" in res.full_text
    assert res.key_findings == []
    assert res.reduction_suggestions == []
    assert len(res.analysis_hash) == 64
    # 历史伪造常量绝不能再出现在输出里
    for fabricated in ("370.50", "250.50", "120.00", "22.00"):
        assert fabricated not in res.full_text


def test_copilot_service_report_analysis_recovers_from_emission_details():
    """主字段为 0 但 emission_details 有真实数据时应正常分析，而非走数据不足分支。"""
    service = CopilotService()
    req = ReportAnalysisRequest(
        report_id=1001,
        enterprise_name="明细企业",
        accounting_period="2026-Q1",
        total_emission=0.0,
        emission_details='{"totalEmission": 500.0, "scope1": 300.0, "scope2": 200.0, "desulf": 10.0}',
    )
    res = service.generate_report_analysis(req)

    assert res.insufficient_data is False
    assert "500.00" in res.full_text
    assert len(res.key_findings) >= 2


def test_copilot_service_policy_qa():
    """Verify policy QA for Scope 1, Scope 2, and default questions.

    2026-11-29：本用例原先直接调用 `answer_policy_question`，本机若配了 `LLM_API_KEY`
    就会打到外部模型（实测 `deepseek-flash`），断言「答案含 0.5703」等于断言**模型的措辞**——
    模型换个说法就偶发失败，而那与被测行为无关。这里强制走规则引擎固定答案：
    因子值是本项目的硬约束（2022 年度全国电网平均 0.5703、单源不按区域），
    必须由代码确定地给出，而不是靠模型复述系统提示。
    """
    service = CopilotService()
    service._call_llm_if_available = lambda *a, **kw: ("", "builtin-rule-engine")

    # Scope 1
    req1 = PolicyQARequest(question="请问什么是范围一直接排放？")
    res1 = service.answer_policy_question(req1)
    assert "直接" in res1.answer
    assert len(res1.relevant_standards) > 0

    # Scope 2
    req2 = PolicyQARequest(question="什么是范围二外购电力？")
    res2 = service.answer_policy_question(req2)
    assert "间接" in res2.answer or "外购" in res2.answer
    # 因子值是用户可见结论，回退成旧年度值必须被这条拦住。
    assert "0.5703" in res2.answer, (
        "范围二答案必须给出 2022 年度全国电网平均排放因子 0.5703；"
        "回退成 2021 年度旧值或其他并行口径（0.5366/0.5856/0.8325）即为错"
    )
    assert "区域电网" not in res2.answer, (
        "范围二答案不得再称「区域电网」：本仓无 region 字段，且区域值属参考口径非履约口径（D-19-04）"
    )

    # Oxidation factor
    req3 = PolicyQARequest(question="碳氧化率OF是什么意思？")
    res3 = service.answer_policy_question(req3)
    assert "氧化" in res3.answer


def test_copilot_service_procurement_advice():
    """Verify shortfall calculation and procurement strategy advice."""
    service = CopilotService()

    # Shortfall > 0 (Risk)
    req_shortfall = ProcurementAdviceRequest(
        enterprise_id=1,
        current_emission=50000.0,
        current_quota=38000.0,
        current_market_price=58.20,
    )
    res_shortfall = service.get_procurement_advice(req_shortfall)
    assert res_shortfall.shortfall_tons == 12000.0
    assert res_shortfall.risk_level == "HIGH"
    assert res_shortfall.estimated_cost > 0
    assert len(res_shortfall.action_items) >= 2

    # Surplus (Quota sufficient)
    req_surplus = ProcurementAdviceRequest(
        enterprise_id=1,
        current_emission=30000.0,
        current_quota=50000.0,
        current_market_price=58.20,
    )
    res_surplus = service.get_procurement_advice(req_surplus)
    assert res_surplus.shortfall_tons == -20000.0
    assert res_surplus.risk_level == "ZERO"
    assert res_surplus.estimated_cost == 0.0


def test_copilot_api_endpoints():
    """Verify HTTP API endpoints for Copilot router."""
    # 1. Report Analysis
    res = client.post(
        "/copilot/report-analysis",
        json={
            "report_id": "test-1",
            "enterprise_name": "测试企业",
            "accounting_period": "2026-Q1",
            "total_emission": 1000.0,
            "scope1_emission": 800.0,
            "scope2_emission": 200.0,
        },
        headers=AUTH_HEADERS,
    )
    assert res.status_code == 200
    data = res.json()
    assert len(data["analysis_hash"]) == 64

    # 2. Policy QA
    res_qa = client.post(
        "/copilot/policy-qa",
        json={"question": "什么是脱硫过程排放？"},
        headers=AUTH_HEADERS,
    )
    assert res_qa.status_code == 200
    assert "脱硫" in res_qa.json()["answer"]

    # 3. Procurement Advice
    res_adv = client.post(
        "/copilot/procurement-advice",
        json={
            "current_emission": 500.0,
            "current_quota": 400.0,
            "current_market_price": 50.0,
        },
        headers=AUTH_HEADERS,
    )
    assert res_adv.status_code == 200
    assert res_adv.json()["shortfall_tons"] == 100.0

    # 4. Status Endpoint
    res_status = client.get("/copilot/status", headers=AUTH_HEADERS)
    assert res_status.status_code == 200
    status_data = res_status.json()
    assert "external_llm_configured" in status_data
    assert "active_model" in status_data
    assert "fallback_rule_engine" in status_data


def test_copilot_fallback_when_external_llm_fails(monkeypatch):
    """When external LLM fails (network timeout/error), service must gracefully fall back to GB/T 32150 rule engine."""
    from unittest.mock import MagicMock

    import httpx

    service = CopilotService()

    # Mock httpx.Client to raise an exception
    def mock_client(*args, **kwargs):
        mock_ctx = MagicMock()
        mock_instance = MagicMock()
        mock_instance.post.side_effect = httpx.ConnectError(
            "Network connection refused"
        )
        mock_ctx.__enter__.return_value = mock_instance
        mock_ctx.__exit__.return_value = False
        return mock_ctx

    monkeypatch.setattr(httpx, "Client", mock_client)

    # 1. Test policy QA fallback
    req_qa = PolicyQARequest(question="请问什么是范围一直接排放？")
    res_qa = service.answer_policy_question(req_qa)
    assert res_qa.model_used == CopilotService.RULE_ENGINE_NAME
    assert "直接" in res_qa.answer
    assert len(res_qa.relevant_standards) > 0

    # 2. Test procurement advice fallback
    req_adv = ProcurementAdviceRequest(
        enterprise_id=1,
        current_emission=50000.0,
        current_quota=38000.0,
        current_market_price=58.20,
    )
    res_adv = service.get_procurement_advice(req_adv)
    assert res_adv.model_used == "DualCarbon-Optimizer-v1.0"
    assert res_adv.shortfall_tons == 12000.0
    assert res_adv.risk_level == "HIGH"
    assert len(res_adv.action_items) >= 2


def test_report_analysis_complete_branch_renders_amounts_without_label_duplication():
    """RV-04 守卫（第四处）：完整分支的金额/占比措辞不得出现机械搭配。

    历史两次瑕疵（本轮引入并修正）：
      ① `_field('脱硫过程', desulf)` 让句子渲染成「脱硫工序申报碳排放 脱硫过程 22.00 吨」
         —— 标签与主语重复；
      ② desulf 缺失时渲染成「占比 未提供%」—— 算不出来就该说算不出来。
    """
    service = CopilotService()
    service._call_llm_if_available = lambda *a, **kw: ("", "builtin-rule-engine")

    # desulf 缺失：不得出现「未提供 吨」「占比 未提供%」
    r1 = service.generate_report_analysis(
        ReportAnalysisRequest(
            report_id=184,
            enterprise_name="X",
            accounting_period="2026-Q4",
            total_emission=1000.0,
            scope1_emission=300.0,
            scope2_emission=700.0,
        )
    )
    t1 = "\n".join(r1.key_findings)
    assert "未提供 吨" not in t1, f"缺失值不得写成「未提供 吨」：{t1}"
    assert "占比 未提供" not in t1, f"算不出的占比不得写成「占比 未提供%」：{t1}"

    # desulf 有值：标签不得重复（「脱硫过程 22.00 吨」这种）
    r2 = service.generate_report_analysis(
        ReportAnalysisRequest(
            report_id=185,
            enterprise_name="X",
            accounting_period="2026-Q4",
            total_emission=1000.0,
            scope1_emission=300.0,
            scope2_emission=700.0,
            desulf_emission=22.0,
        )
    )
    t2 = "\n".join(r2.key_findings)
    assert "碳排放 22.00 吨" in t2, f"金额应正常渲染：{t2}"
    assert "脱硫过程 22.00" not in t2, f"标签与主语不得重复：{t2}"
