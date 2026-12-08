package com.oaiss.chain.controller;

import com.oaiss.chain.annotation.AuditLog;
import com.oaiss.chain.annotation.DataIsolation;
import com.oaiss.chain.annotation.RateLimit;
import com.oaiss.chain.dto.ApiResponse;
import com.oaiss.chain.dto.BatchCertifyRequest;
import com.oaiss.chain.dto.BatchCertifyResponse;
import com.oaiss.chain.dto.CarbonReportRequest;
import com.oaiss.chain.dto.CarbonReportResponse;
import com.oaiss.chain.dto.CoalOxidationRateRequest;
import com.oaiss.chain.dto.MyTodoCountResponse;
import com.oaiss.chain.dto.PowerGenerationCalculationRequest;
import com.oaiss.chain.dto.PowerGenerationCalculationResponse;
import com.oaiss.chain.dto.PowerGridCalculationRequest;
import com.oaiss.chain.dto.PowerGridCalculationResponse;
import com.oaiss.chain.dto.PriorPeriodParamsResponse;
import com.oaiss.chain.dto.ReviewRequest;
import com.oaiss.chain.dto.TemplatePreviewResponse;
import com.oaiss.chain.excel.TemplateType;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.CarbonService;
import com.oaiss.chain.service.CarbonTemplateService;
import com.oaiss.chain.service.PowerGenerationFormulaService;
import com.oaiss.chain.service.PowerGridFormulaService;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * ==============================================================================
 * 【业务模块】：03. 碳核算与排放报告生命周期管理 (Carbon Accounting)
 * 【服务角色】：企业用户 (ENTERPRISE)、核查员 (REVIEWER)、系统管理员 (ADMIN)、监管机构 (THIRD_PARTY)
 * 【对应前端页面与路由】：
 *   - 企业端填报: views/enterprise/CarbonUpload.vue -> 路由: /enterprise/carbon/upload
 *     （含模板导出/导入：下载国标模板、上传填好的 xlsx 并预览排放量）
 *   - 国标公式计算器: views/enterprise/CarbonFormulaCalculator.vue -> 路由: /enterprise/carbon-formula
 *   - 核查员初审列表: views/auditor/AuditList.vue -> 路由: /auditor/audit/list
 *   - 管理员终审上链: views/admin/VerifyList.vue -> 路由: /admin/verify/list
 *   - 管理员报告监管: views/admin/SystemCarbon.vue -> 路由: /admin/system/carbon
 *   - 监管看板穿透审计: views/third-party/Monitor.vue -> 路由: /third-party/monitor
 * 【调用前端 API 模块】：src/api/carbon.ts, src/api/carbonFormula.ts, src/api/carbonTemplate.ts
 * ==============================================================================
 */
@RestController
@RequestMapping("/carbon")
@RequiredArgsConstructor
@Tag(name = "03. Carbon Accounting", description = "Carbon report submission, review, certification, and formula calculations")
@SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "构造器注入的是 Spring 单例服务 Bean，Lombok 持有引用是框架约定。")
public class CarbonController {

    /** xlsx 精确 MIME 类型：下载响应不得回退为 octet-stream 或由浏览器自行猜测。 */
    private static final MediaType XLSX_MEDIA_TYPE = MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

    private final CarbonService carbonService;
    private final PowerGridFormulaService powerGridFormulaService;
    private final PowerGenerationFormulaService powerGenerationFormulaService;
    private final CarbonTemplateService carbonTemplateService;
    /** 行业基准值只读查询（企业填报侧展示用；写操作仍只在 AdminController） */
    private final com.oaiss.chain.service.IndustryBenchmarkService industryBenchmarkService;

    /**
     * 【业务功能】：企业用户创建碳排放核算报告草稿（保存草稿）
     * 【对应前端页面】：views/enterprise/CarbonUpload.vue (/enterprise/carbon/upload)
     * 【对应前端API】：api/carbon.ts -> createReport()
     * 【可见UI操作】：填报范围一/范围二排碳数据后，点击卡片下方【保存为草稿】按钮
     */
    @AuditLog(module = "碳核算管理", action = "Create carbon report", description = "碳核算管理 Create carbon report")
    @PostMapping("/reports")
    @Operation(
            summary = "Create carbon report",
            description = "Enterprise users create draft carbon reports.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200",
                    description = "Report created",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = CarbonReportResponse.class))
            )
    })
    @PreAuthorize("hasRole('ENTERPRISE')")
    @DataIsolation
    public ApiResponse<CarbonReportResponse> createReport(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @Valid @RequestBody CarbonReportRequest request) {
        return ApiResponse.success(carbonService.createReport(currentUser, request), "报告创建成功");
    }

    /**
     * 【业务功能】：企业正式提交碳报告进入第三方核查审核流程
     * 【对应前端页面】：views/enterprise/CarbonUpload.vue (/enterprise/carbon/upload)
     * 【对应前端API】：api/carbon.ts -> submitReport()
     * 【可见UI操作】：点击报告列表或填报卡片中的【提交审核】按钮，自动触发RSA数字签名并流转
     */
    @AuditLog(module = "碳核算管理", action = "SUBMITREPORT", description = "碳核算管理 SUBMITREPORT")
    @PostMapping("/reports/{reportId}/submit")
    @Operation(
            summary = "Submit carbon report",
            description = "Submit a draft report for reviewer audit.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @PreAuthorize("hasRole('ENTERPRISE')")
    @DataIsolation
    public ApiResponse<CarbonReportResponse> submitReport(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @PathVariable Long reportId) {
        return ApiResponse.success(carbonService.submitReport(currentUser, reportId), "报告提交成功");
    }

    /**
     * 【业务功能】：根据报告ID查询单个碳报告的完整明细数据与结构化因子
     * 【对应前端页面】：views/enterprise/CarbonUpload.vue, views/auditor/AuditList.vue,
     *                 views/enterprise/CarbonReportDetail.vue（上链履历）
     * 【对应前端API】：api/carbon.ts -> getReport()
     * 【可见UI操作】：点击报告行操作列的【查看详情】链接展开抽屉；详情页展开「上链履历」
     *
     * <p><b>为什么链上履历走这里的可选参数，而不是 {@code /blockchain/report/{id}}：</b>
     * 后者明确排除 ENTERPRISE（{@code BlockchainControllerTest} 逐字断言），
     * 而详情页是 ENTERPRISE-only 路由；放宽那个端点的角色会把全平台链上记录
     * 暴露给任一企业（CR-01 的安全边界）。这里复用的是已经做过归属校验的详情路径。</p>
     *
     * <p>{@code includeChainHistory} 默认 false：不展开折叠区就不会打 Fabric
     * （T-22-14）。携带该参数时链码异常不阻断详情主数据——{@code chainVersions}
     * 留 null，前端渲染「上链履历暂不可用」+ 刷新。</p>
     */
    @AuditLog(module = "碳核算管理", action = "GETREPORT", description = "碳核算管理 GETREPORT")
    @GetMapping("/reports/{reportId}")
    @Operation(
            summary = "Get report detail",
            description = "Retrieve a carbon report by id, optionally including on-chain version history.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    public ApiResponse<CarbonReportResponse> getReport(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @PathVariable Long reportId,
            @Parameter(description = "Include on-chain version history (defaults to false)")
            @RequestParam(name = "includeChainHistory", required = false, defaultValue = "false")
            boolean includeChainHistory) {
        return ApiResponse.success(carbonService.getReport(currentUser, reportId, includeChainHistory));
    }

    /**
     * 【业务功能】：管理员/监管端/核查员分页检索全平台碳核算报告列表
     * 【对应前端页面】：views/admin/VerifyList.vue, views/admin/SystemCarbon.vue, views/third-party/Monitor.vue
     * 【对应前端API】：api/carbon.ts -> getReportList()
     * 【可见UI操作】：进入报告管理或认证列表，按企业名称、状态过滤查询
     */
    @AuditLog(module = "碳核算管理", action = "LISTREPORTS", description = "碳核算管理 LISTREPORTS")
    @GetMapping("/reports")
    @Operation(
            summary = "List reports",
            description = "Paginated query for carbon reports.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @PreAuthorize("hasAnyRole('ADMIN', 'REVIEWER', 'THIRD_PARTY')")
    public ApiResponse<Page<CarbonReportResponse>> listReports(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @RequestParam(required = false) Long enterpriseId,
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") Integer page,
            @RequestParam(defaultValue = "10") Integer size) {
        return ApiResponse.success(carbonService.listReports(currentUser, enterpriseId, status, keyword, page, size));
    }

    /**
     * 【业务功能】：企业用户分页查询自身提报的历史碳核算报告
     * 【对应前端页面】：views/enterprise/CarbonUpload.vue (/enterprise/carbon/upload), views/enterprise/CompanyDashboard.vue
     * 【对应前端API】：api/carbon.ts -> getMyReports()
     * 【可见UI操作】：填报页面下方“历史填报记录”表格自动分页加载与状态展示
     */
    @AuditLog(module = "碳核算管理", action = "LISTMYREPORTS", description = "碳核算管理 LISTMYREPORTS")
    @GetMapping("/my-reports")
    @Operation(
            summary = "List my reports",
            description = "Enterprise users query their own reports.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @PreAuthorize("hasRole('ENTERPRISE')")
    @DataIsolation
    public ApiResponse<Page<CarbonReportResponse>> listMyReports(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false) String title,
            @RequestParam(required = false) String accountingPeriod,
            @RequestParam(defaultValue = "1") Integer page,
            @RequestParam(defaultValue = "10") Integer size) {
        return ApiResponse.success(carbonService.listMyReports(currentUser, status, title, accountingPeriod, page, size));
    }

    /**
     * 【业务功能】：企业用户查询自身「待办」报告数量（草稿 + 被驳回）
     * 【对应前端页面】：views/enterprise/CompanyDashboard.vue（工作台，/enterprise/company/dashboard）卡片 ②
     * 【对应前端API】：api/carbon.ts -> getMyTodoCount()
     * 【可见UI操作】：工作台「待办事项」卡片显示 N 件，副标题「草稿 x · 驳回 y」；失败显示 `—`
     *
     * <p><b>刻意没有任何 {@code @RequestParam}</b>（T-16-01 / T-16-02）：统计哪家企业
     * 完全由登录态派生（{@code CarbonService#countMyTodoReports} 的签名只有
     * {@code JwtUserDetails}）。一旦这里接受 {@code enterpriseId}，企业 A 就能用
     * 企业 B 的 ID 探测对手方的待办规模——这是水平越权，且不需要任何响应字段泄露
     * 报告内容，一个整数就够了。因此「无入参」不是简化的结果，而是安全设计本身；
     * 后续若有人想加筛选参数（例如按状态过滤），必须先证明它无法影响租户归属。</p>
     */
    @AuditLog(module = "碳核算管理", action = "MYTODOCOUNT", description = "碳核算管理 MYTODOCOUNT")
    @GetMapping("/my-todo-count")
    @Operation(
            summary = "Count my todo reports",
            description = "企业自身待办（草稿 + 被驳回）数量。无任何请求参数；企业身份由登录态派生。",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @PreAuthorize("hasRole('ENTERPRISE')")
    @DataIsolation
    public ApiResponse<MyTodoCountResponse> countMyTodoReports(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser) {
        return ApiResponse.success(carbonService.countMyTodoReports(currentUser));
    }

    /**
     * 【业务功能】：企业用户删除草稿状态的碳报告
     * 【对应前端页面】：views/enterprise/CarbonUpload.vue (/enterprise/carbon/upload)
     * 【对应前端API】：api/carbon.ts -> deleteReport()
     * 【可见UI操作】：草稿状态报告行点击【删除】图标并在确认弹窗中确认
     */
    @AuditLog(module = "碳核算管理", action = "DELETEREPORT", description = "碳核算管理 DELETEREPORT")
    @DeleteMapping("/reports/{reportId}")
    @Operation(
            summary = "Delete report",
            description = "Delete a draft report.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @PreAuthorize("hasRole('ENTERPRISE')")
    @DataIsolation
    public ApiResponse<Void> deleteReport(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @PathVariable Long reportId) {
        carbonService.deleteReport(currentUser, reportId);
        return ApiResponse.success();
    }

    /**
     * 【业务功能】：企业修改草稿或被驳回的碳报告并重新提交
     * 【对应前端页面】：views/enterprise/CarbonUpload.vue (/enterprise/carbon/upload)
     * 【对应前端API】：api/carbon.ts -> updateReport()
     * 【可见UI操作】：报告列表中状态为「草稿」或「已驳回」的行点击【修改】打开编辑弹窗
     */
    @AuditLog(module = "碳核算管理", action = "UPDATEREPORT", description = "碳核算管理 UPDATEREPORT")
    @PutMapping("/reports/{reportId}")
    @Operation(
            summary = "Update report",
            description = "Update a draft or rejected report, then recalculate totals.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @PreAuthorize("hasRole('ENTERPRISE')")
    @DataIsolation
    public ApiResponse<CarbonReportResponse> updateReport(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @PathVariable Long reportId,
            @Valid @RequestBody CarbonReportRequest request) {
        return ApiResponse.success(carbonService.updateReport(currentUser, reportId, request), "报告更新成功");
    }

    /**
     * 【业务功能】：核查员初审评审报告（审核通过或驳回修改并附审核意见）
     * 【对应前端页面】：views/auditor/AuditList.vue (/auditor/audit/list)
     * 【对应前端API】：api/carbon.ts -> reviewReport()
     * 【可见UI操作】：审核抽屉审查凭证后，点击【通过审核】或【驳回修改】按钮提交
     */
    @AuditLog(module = "碳核算管理", action = "REVIEWREPORT", description = "碳核算管理 REVIEWREPORT")
    @PostMapping("/review")
    @Operation(
            summary = "Review report",
            description = "Reviewer approves or rejects a submitted report.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @PreAuthorize("hasRole('REVIEWER')")
    public ApiResponse<CarbonReportResponse> reviewReport(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @Valid @RequestBody ReviewRequest request) {
        return ApiResponse.success(carbonService.reviewReport(currentUser, request), "审核完成");
    }

    /**
     * 【业务功能】：对已审核通过的碳报告执行上链补救或审核后驳回（方案 A 后的补救入口）
     * 【对应前端页面】：views/auditor/VerifyList.vue (/auditor/verify/list)
     * 【对应前端API】：api/carbon.ts -> certifyReport()
     * 【可见UI操作】：认证列表单条记录操作列点击【上链补救】/【驳回】
     * <p>
     * 职责变更（2026-10-21 · 方案 A）：原始需求规定「当数据审核员点击提交碳排放报告后，
     * 系统后台自动将该报告进行上链」——上链已并入 {@code POST /carbon/review} 审核通过流程。
     * 本端点保留为**幂等补救入口**：自动上链失败（链端抖动）时由审核员重试，
     * 或对审核通过的报告执行合规驳回。权限由 ADMIN 收敛为 REVIEWER（ADMIN 保留运维兜底）。
     */
    @AuditLog(module = "碳核算管理", action = "CERTIFYREPORT", description = "碳核算管理 CERTIFYREPORT")
    @PostMapping("/certify")
    @Operation(
            summary = "Certify report (remediation)",
            description = "Remediation entry: retry on-chain for an approved report whose auto-commit failed, or reject after review.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @PreAuthorize("hasRole('REVIEWER') or hasRole('ADMIN')")
    public ApiResponse<CarbonReportResponse> certifyReport(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @Valid @RequestBody ReviewRequest request) {
        return ApiResponse.success(carbonService.certifyReport(currentUser, request), "认证完成");
    }

    /**
     * 【业务功能】：批量上链补救——对多份自动上链失败的已审核报告重试存证（方案 A 补救路径）
     * 【对应前端页面】：views/auditor/VerifyList.vue (/auditor/verify/list)
     * 【对应前端API】：api/carbon.ts -> batchCertifyReports()
     * 【可见UI操作】：勾选多个复选框后点击表格上方的【批量上链补救】按钮
     */
    @AuditLog(module = "碳核算管理", action = "BATCH_CERTIFY", description = "碳核算管理 批量认证报告上链")
    @PostMapping("/certify/batch")
    @Operation(
            summary = "Batch certify reports",
            description = "Admin batch certifies approved reports and pushes them on-chain or batch rejects certification.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @PreAuthorize("hasRole('REVIEWER') or hasRole('ADMIN')")
    public ApiResponse<BatchCertifyResponse> batchCertifyReports(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @Valid @RequestBody BatchCertifyRequest request) {
        return ApiResponse.success(carbonService.batchCertifyReports(currentUser, request), "批量认证处理完成");
    }

    /**
     * [DEFENSE-TRACE-CARBON-CALC-01]
     * 【业务功能】：GB/T 32150 电网行业碳排放公式核算（六氟化硫泄漏与线损模型）
     * 【对应前端页面】：views/enterprise/CarbonFormulaCalculator.vue (/enterprise/carbon-formula)
     * 【对应前端API】：api/carbonFormula.ts -> calculatePowerGrid()
     * 【可见UI操作】：在“电网输配核算”Tab录入参数后点击【计算电网排放量】按钮
     * 【底层核心服务】：PowerGridFormulaService.calculate
     */
    @PostMapping("/calculate/power-grid")
    @Operation(
            summary = "Calculate power-grid emission",
            description = "Run the GB/T 32150-2015 power-grid formula.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    // v3.0：企业主路径改为「两数填报」，本端点退回为**内部核算工具**。
    // 纯计算无副作用，给审核员用于复算核对、管理员用于对账排查。
    // 企业不再可调 → 旧 25 参路径对企业真正关闭（不只是 UI 隐藏）。
    @PreAuthorize("hasAnyRole('ADMIN', 'REVIEWER')")
    @AuditLog(module = "碳核算管理", action = "CALCULATE_POWER_GRID_EMISSION")
    public ApiResponse<PowerGridCalculationResponse> calculatePowerGrid(
            @Valid @RequestBody PowerGridCalculationRequest request) {
        return ApiResponse.success(powerGridFormulaService.calculate(request));
    }

    /**
     * [DEFENSE-TRACE-CARBON-CALC-02]
     * 【业务功能】：GB/T 32150 发电行业综合碳排放公式核算（化石燃烧、脱硫与净购入电力25参）
     * 【对应前端页面】：views/enterprise/CarbonFormulaCalculator.vue (/enterprise/carbon-formula)
     * 【对应前端API】：api/carbonFormula.ts -> calculatePowerGeneration()
     * 【可见UI操作】：在“火力发电核算”Tab录入机组数据后点击【计算发电综合排放】按钮
     * 【底层核心服务】：PowerGenerationFormulaService.calculate
     */
    @PostMapping("/calculate/power-generation")
    @Operation(
            summary = "Calculate power-generation emission",
            description = "Run the GB/T 32150-2015 power-generation formula.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    // v3.0：同上，退回内部核算工具（纯计算，无副作用）。
    @PreAuthorize("hasAnyRole('ADMIN', 'REVIEWER')")
    @AuditLog(module = "碳核算管理", action = "CALCULATE_POWER_GENERATION_EMISSION")
    public ApiResponse<PowerGenerationCalculationResponse> calculatePowerGeneration(
            @Valid @RequestBody PowerGenerationCalculationRequest request) {
        return ApiResponse.success(powerGenerationFormulaService.calculate(request));
    }

    /**
     * 【业务功能】：燃煤碳氧化率实测值反推计算（根据炉渣、飞灰含碳量测算燃烧充分度）
     * 【对应前端页面】：views/enterprise/CarbonFormulaCalculator.vue (/enterprise/carbon-formula)
     * 【对应前端API】：api/carbonFormula.ts -> calculateCoalOxidationRate()
     * 【可见UI操作】：点击【反推实测碳氧化率】弹窗录入灰渣化验数据并点击【确认反推】
     */
    @PostMapping("/calculate/power-generation/oxidation-rate")
    @Operation(
            summary = "Calculate coal oxidation rate from ash",
            description = "Calculate coal carbon oxidation rate (OF) based on slag and fly ash carbon content measurements (GB/T 32150-2015).",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    // v3.0：灰渣反推碳氧化率同属纯计算工具，退回内部使用。
    @PreAuthorize("hasAnyRole('ADMIN', 'REVIEWER')")
    @AuditLog(module = "碳核算管理", action = "CALCULATE_COAL_OXIDATION_RATE", description = "计算燃煤碳氧化率实测反推")
    public ApiResponse<java.math.BigDecimal> calculateCoalOxidationRate(
            @Valid @RequestBody CoalOxidationRateRequest request) {
        return ApiResponse.success(powerGenerationFormulaService.calculateOxidationRateFromAsh(request));
    }

    /**
     * 【业务功能】：导入并预览 GB/T 32150 碳核算填报模板（系统按表头自动识别发电/电网）
     * 【对应前端页面】：views/enterprise/CarbonUpload.vue (/enterprise/carbon/upload)
     * 【对应前端API】：api/carbonTemplate.ts -> importTemplate()
     * 【可见UI操作】：点击「导入数据」选择填好的 xlsx，页面展示逐单元格错误或排放量预览
     * <p>
     * {@code valid=false}（模板能被识别但内容需修正）仍是 HTTP 200：
     * 它是业务结果，不是请求错误，前端可直接渲染 {@code errors} 清单。
     * <p>
     * {@code recordParams = false}：{@code MultipartFile} 无法被审计切面序列化，
     * 强行记录只会得到空串；文件名/类型/行数/错误数由 {@code CarbonTemplateService} 日志承担。
     * <p>
     * <b>本端点不加 {@code @DataIsolation}：预览不读库、不写库。</b>
     */
    @AuditLog(module = "碳核算管理", action = "IMPORT_CARBON_TEMPLATE",
            recordParams = false, description = "导入碳核算填报模板")
    // 仓内唯一「解压 + POI 解析」端点：一个 5MB xlsx 展开后可达数百 MB，
    // 不限流等于给单账号一个低成本的 CPU/内存放大器。10 次/分钟对上手工改表足够宽松
    // （改一次表、传一次，正常节奏远低于此），对脚本刷则直接截断。
    @RateLimit(key = "carbon:template:import", limit = 10, period = 60,
            limitType = RateLimit.LimitType.USER)
    @PostMapping(value = "/reports/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(
            summary = "Import carbon template",
            description = "Parse and validate an uploaded template, returning a preview with computed emissions.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200",
                    description = "Preview returned (valid=false when cells need correction)",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = TemplatePreviewResponse.class))
            ),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "400",
                    description = "File type or size rejected"
            )
    })
    // v3.0：企业主路径已改「两数填报」，模板导入退回为**管理员运维通道**
    // （批量导入、历史数据回填、问题排查）。不是给审核员——它会产出草稿数据，
    // 审核员不应有写企业业务数据的权能。@AuditLog 已记录每次调用，
    // 管理员代填行为可追溯（见 action=IMPORT_CARBON_TEMPLATE）。
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<TemplatePreviewResponse> importTemplate(
            @Parameter(description = "填报模板文件（.xlsx）", required = true)
            @RequestPart("file") MultipartFile file) {
        TemplatePreviewResponse preview = carbonTemplateService.importAndPreview(file);
        return ApiResponse.success(preview, preview.isValid() ? "模板解析成功" : "模板存在待修正项");
    }

    /**
     * 【业务功能】：下载 GB/T 32150 碳核算填报模板（发电 25 参 / 电网 9 参）
     * 【对应前端页面】：views/enterprise/CarbonUpload.vue (/enterprise/carbon/upload)
     * 【对应前端API】：api/carbonTemplate.ts -> downloadTemplate()
     * 【可见UI操作】：点击「导出模板」按钮，选择发电或电网模板后下载 xlsx
     * <p>
     * 本端点返回二进制而非 {@code ApiResponse} 信封：xlsx 字节流不能被 JSON 包装。
     * 文件名由服务端按枚举生成（不含任何用户输入），并同时写入 RFC 5987 的
     * {@code filename*}，中文名在浏览器里才稳定；{@code nosniff} 阻止 MIME 嗅探。
     * <p>
     * <b>本端点不加 {@code @DataIsolation}：不读取任何业务数据，也不写库。</b>
     */
    @AuditLog(module = "碳核算管理", action = "DOWNLOAD_CARBON_TEMPLATE", description = "下载碳核算填报模板")
    @GetMapping("/templates/{type}")
    @Operation(
            summary = "Download carbon template",
            description = "Download the GB/T 32150 carbon accounting template as an xlsx binary.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200",
                    description = "xlsx binary template",
                    content = @Content(mediaType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
            ),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "400",
                    description = "Unsupported template type"
            )
    })
    // v3.0：模板下载是**运维取模板**用途（只读、无业务副作用），仅 ADMIN。
    // 企业不再需要——它填两个数，不填模板。
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<byte[]> downloadTemplate(@PathVariable String type) {
        byte[] bytes = carbonTemplateService.generateTemplate(type);
        String encodedFilename = URLEncoder.encode(templateFilename(type), StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .contentType(XLSX_MEDIA_TYPE)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + encodedFilename + "\"; filename*=UTF-8''" + encodedFilename)
                .header("X-Content-Type-Options", "nosniff")
                .body(bytes);
    }

    /** 模板文件名由枚举派生，不接受用户输入（T-09-19）。 */
    private static String templateFilename(String type) {
        return switch (TemplateType.fromCode(type)) {
            case POWGEN_25 -> "OAISS_发电企业碳核算模板.xlsx";
            case POWERGRID_9 -> "OAISS_电网企业碳核算模板.xlsx";
        };
    }

    /**
     * 【业务功能】：查询指定企业上一期可沿用的稳定参数与来源（REQ-P-04 / REQ-P-05）
     * 【对应前端页面】：views/enterprise/CarbonUpload.vue (/enterprise/carbon/upload) 的报表单弹窗
     * 【对应前端API】：api/carbon.ts -> getPriorPeriodParams()
     * 【可见UI操作】：创建态选定核算周期后，煤种小节的化验单字段被预填并在每个值旁显示 ⓘ 来源
     * <p>
     * <b>企业角色不接受企业标识</b>：企业由 {@code @AuthenticationPrincipal} 派生，
     * 传入的 {@code enterpriseId} 被服务层完全忽略。
     * <b>审核与管理角色必须显式指定企业</b>（D-20-02：审核员复算核对需要跨企业读取）。
     * 这是 T-15-01 / T-15-02 的结构性防线的延续——形式从「签名里没有 ID」升级为
     * 「有 ID 但企业角色不读它」。
     * <p>
     * {@code found=false} 仍是 HTTP 200：它是业务结果（无上期/上期被驳回），
     * 前端据 {@code reason} 显示一行说明，不需要当成错误处理。
     */
    @AuditLog(module = "碳核算管理", action = "PRIORPERIODPARAMS", description = "碳核算管理 查询沿用上期参数")
    @GetMapping("/prior-params")
    @Operation(
            summary = "Get prior period params",
            description = "Derive the previous reporting period's stable carbon params, with provenance. "
                    + "Enterprise callers get their own enterprise from credentials and any supplied "
                    + "enterpriseId is ignored; REVIEWER/ADMIN must supply enterpriseId. "
                    + "Rejected reports are excluded.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200",
                    description = "Prior period params (found=false carries a reason instead)",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = PriorPeriodParamsResponse.class))
            ),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "403",
                    description = "Forbidden - caller is neither an enterprise, reviewer nor admin account"
            ),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "400",
                    description = "enterpriseId missing for a reviewer/admin caller"
            )
    })
    @PreAuthorize("hasAnyRole('ADMIN', 'REVIEWER', 'ENTERPRISE')")
    public ApiResponse<PriorPeriodParamsResponse> getPriorPeriodParams(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @Parameter(description = "被查询企业ID；仅 ADMIN/REVIEWER 需要且必须提供，企业角色忽略")
            @RequestParam(required = false) Long enterpriseId,
            @Parameter(description = "目标核算年度", required = true)
            @RequestParam Integer year,
            @Parameter(description = "目标核算季度 1-4；年度报告不传")
            @RequestParam(required = false) Integer quarter) {
        // 企业角色传什么 enterpriseId 都不往下传：服务层据此走凭据派生。
        // 与服务层 resolveEnterpriseForPriorParams 的角色判定重复，是刻意的双层防线（T-20-01）——
        // 任一层被误改，另一层仍然拒绝跨企业读取。
        Long effectiveEnterpriseId = canPickEnterprise(currentUser) ? enterpriseId : null;
        return ApiResponse.success(
                carbonService.getPriorPeriodParams(currentUser, effectiveEnterpriseId, year, quarter));
    }

    /** null 安全的「可指定企业」判定：仅 ADMIN / REVIEWER（形状与 CarbonService 内的判定一致）。 */
    private static boolean canPickEnterprise(JwtUserDetails currentUser) {
        java.util.List<String> roles = currentUser == null ? null : currentUser.getRoles();
        return roles != null && (roles.contains("ADMIN") || roles.contains("REVIEWER"));
    }

    /**
     * 【业务功能】：查询行业发电基准值（2024/2025/2026 三年 × I/II/III/IV 四类机组），
     *              供企业填报时在「企业档案」只读层展示（REQ-P-02）
     * 【对应前端页面】：views/enterprise/CarbonReportForm.vue（CarbonUpload.vue 的报表单弹窗）
     * 【对应前端API】：api/carbon.ts -> getIndustryBenchmarks()
     * 【可见UI操作】：创建态打开「企业档案」折叠组，看到 4 行 × 3 列的基准值表
     * <p>
     * <b>为什么不能复用 {@code AdminController} 的 {@code /admin/benchmarks}</b>：
     * 那个端点要求 {@code hasRole('ADMIN')}，企业角色读不到，而 REQ-P-02 要求企业
     * 在填报侧看到基准值。因此这里开一个**只读**的 ENTERPRISE 入口。
     * <p>
     * <b>只读，且不扩成写接口</b>（T-15-14）：本类只加只读查询映射；
     * 基准值的新增/更新/删除仍只走 {@code AdminController}（ADMIN 角色）。
     * <p>
     * <b>不泄漏企业私有数据</b>（T-15-13）：基准值是生态环境部公开发布的行业缺省值
     * （{@code V26__seed_power_benchmarks.sql} 三源交叉验证），不是任何企业的数据。
     */
    @AuditLog(module = "碳核算管理", action = "LIST_BENCHMARKS", description = "碳核算管理 查询行业基准值")
    @GetMapping("/benchmarks")
    @Operation(
            summary = "List industry benchmarks",
            description = "Read-only list of published power-generation benchmarks for the "
                    + "enterprise filing form. Public policy values, not tenant data.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200",
                    description = "Benchmark list (empty when the year has not been seeded)",
                    content = @Content(mediaType = "application/json")
            ),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "403",
                    description = "Forbidden - caller is not an enterprise account"
            )
    })
    @PreAuthorize("hasRole('ENTERPRISE')")
    public ApiResponse<java.util.List<com.oaiss.chain.entity.IndustryBenchmark>> listBenchmarks(
            @Parameter(description = "基准年度，不传则返回全部年度", example = "2026")
            @RequestParam(required = false) Integer year) {
        return ApiResponse.success(industryBenchmarkService.list(year));
    }

    /**
     * 【业务功能】：导出碳核算报告标准 Excel 模板（带参填报模板）
     * 【对应前端页面】：views/enterprise/CarbonReportDetail.vue (/carbon/reports/:id)
     * 【对应前端API】：api/carbon.ts -> exportReportExcel()
     * 【可见UI操作】：点击详情页顶部「导出 Excel」按钮
     * <p>
     * 本端点返回二进制而非 {@code ApiResponse} 信封：xlsx 字节流不能被 JSON 包装。
     * 文件名由服务端按固定规则生成，并同时写入 RFC 5987 的 {@code filename*}，
     * 中文名在浏览器中稳定解析；{@code nosniff} 阻止 MIME 嗅探。
     */
    @AuditLog(module = "碳核算管理", action = "EXPORT_REPORT_EXCEL", description = "导出碳核算报告Excel")
    @GetMapping("/reports/{reportId}/export/excel")
    @Operation(
            summary = "Export carbon report excel",
            description = "Export carbon accounting report as a pre-filled standard Excel template binary.",
            security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "200",
                    description = "xlsx binary report template",
                    content = @Content(mediaType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
            ),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "403",
                    description = "Forbidden - Enterprise ownership violation"
            ),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(
                    responseCode = "404",
                    description = "Report not found"
            )
    })
    @PreAuthorize("hasRole('ENTERPRISE') or hasRole('REVIEWER') or hasRole('ADMIN') or hasRole('THIRD_PARTY')")
    public ResponseEntity<byte[]> exportReportExcel(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @PathVariable Long reportId) {
        byte[] bytes = carbonTemplateService.exportReportExcel(currentUser, reportId);
        String filename = URLEncoder.encode("碳核算报告_" + reportId + ".xlsx", StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .contentType(XLSX_MEDIA_TYPE)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"" + filename + "\"; filename*=UTF-8''" + filename)
                .header("X-Content-Type-Options", "nosniff")
                .body(bytes);
    }
}
