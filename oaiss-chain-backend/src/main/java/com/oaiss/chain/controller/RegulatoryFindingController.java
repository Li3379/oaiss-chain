package com.oaiss.chain.controller;

import com.oaiss.chain.annotation.AuditLog;
import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.ApiResponse;
import com.oaiss.chain.dto.EnterpriseInferenceResponse;
import com.oaiss.chain.entity.RegulatoryFinding;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.RegulatoryFindingService;
import com.oaiss.chain.service.ml.EnterpriseInferenceService;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

/**
 * ==============================================================================
 * 【业务模块】：26. 监管线索 (Regulatory Finding)
 * 【服务角色】：第三方监管（本职）、管理员（运维排障）
 * 【对应前端页面】：views/third-party/Monitor.vue (/third-party/monitor) — 线索清单区块
 * 【对应前端API】：src/api/regulatoryFinding.ts -> listFindings / resolveFinding / scanNow
 * 【可见UI操作】：监管在工作台查看未处置线索 → 展开触发依据 → 标记已处置
 *
 * 【授权口径】：
 *   监管看线索、处置线索（记录自己的处理动作）都是本职，属只读延伸——
 *   处置线索不改变任何业务状态，只是给这条"发现"打上处理标记。
 *   手动触发扫描仅管理员（运维动作，且会对全表跑聚合）。
 *   **管理员也保留只读可见性**，便于排障时确认系统是否真的在产出线索。
 * ==============================================================================
 */
@Tag(name = "26. 监管线索", description = "监管线索查询、处置标记、手动触发扫描")
@RestController
@RequestMapping("/regulatory")
@RequiredArgsConstructor
@SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "构造器注入的是 Spring 单例服务 Bean，Lombok 持有引用是框架约定。")
public class RegulatoryFindingController {

    private final RegulatoryFindingService findingService;
    /**
     * 由境况推断生成线索需要服务端**自己**重跑推断——绝不接受客户端传来的风险数值，
     * 否则等于让系统为伪造的 {@code isAnomaly=true} 背书（T-12-09）。
     */
    private final EnterpriseInferenceService enterpriseInferenceService;

    /**
     * 【业务功能】：分页查询线索（默认未处置；可回看已处置）
     *
     * <p><b>处置回看（T2）：</b>只查未处置时，监管处置完一条线索它就彻底消失，
     * 审计无法回答「这条是谁在什么时候处理的」。三个可选参数由服务层解释，
     * 本层只做透传（Controller 不承载查询口径）。</p>
     */
    @AuditLog(module = "监管线索", action = "LIST_FINDINGS", description = "监管线索 查询")
    @GetMapping("/findings")
    @PreAuthorize("hasAnyRole('THIRD_PARTY', 'ADMIN')")
    @Operation(summary = "查询线索", description = "默认按严重等级排序返回未处置线索；可按处置状态回看历史")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "查询成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    public ApiResponse<Page<RegulatoryFinding>> listFindings(
            @Parameter(description = "页码（从1开始）", example = "1") @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页大小", example = "20") @RequestParam(defaultValue = "20") Integer size,
            @Parameter(description = "处置状态：true=仅已处置，false=仅待处置，不传=按 all 决定")
            @RequestParam(required = false) Boolean resolved,
            @Parameter(description = "true=返回全部（含已处置）；仅在未传 resolved 时生效")
            @RequestParam(defaultValue = "false") boolean all) {
        return ApiResponse.success(findingService.listFindings(page, size, resolved, all));
    }

    /**
     * 【业务功能】：标记线索已处置。
     *
     * <p>注意：处置线索不改变任何业务状态（不冻结、不扣分、不下市），
     * 只记录监管已看过并处理了这条发现。真正影响企业状态的动作走管理员，
     * 以守住「监管不干预市场」的定位。
     */
    @AuditLog(module = "监管线索", action = "RESOLVE_FINDING", description = "监管线索 处置")
    @PutMapping("/findings/{findingId}/resolve")
    @PreAuthorize("hasAnyRole('THIRD_PARTY', 'ADMIN')")
    @Operation(summary = "标记线索已处置", description = "记录监管的处理动作，不改变业务状态")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "处置成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "线索已处置"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    public ApiResponse<RegulatoryFinding> resolveFinding(
            @Parameter(description = "线索ID", required = true, example = "1") @PathVariable Long findingId,
            @RequestBody(required = false) ResolveRequest request,
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser) {
        String note = request != null ? request.note() : null;
        return ApiResponse.success(findingService.resolve(findingId, currentUser.getUserId(), note));
    }

    /**
     * 【业务功能】：手动触发一轮监管核查（运维动作，定时任务之外的补偿入口）
     */
    @AuditLog(module = "监管线索", action = "TRIGGER_SCAN", description = "监管线索 手动扫描")
    @PostMapping("/scan")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "手动触发核查", description = "立即对全部企业跑一轮线索聚合，返回本轮产出统计")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "扫描完成"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    public ApiResponse<Integer> triggerScan() {
        return ApiResponse.success(findingService.scanAll().size());
    }

    /**
     * 【业务功能】：查询未履约清单——实排超出配额且尚未用碳信用抵扣完的报告
     *
     * <p>用途：监管要知道「哪些企业超排了、还差多少吨」。
     * 线索列表（{@code /findings}）只回答「有没有问题」，
     * 本端点回答「差多少」——后者才是催缴与处罚的依据。
     *
     * <p>缺口算法：{@code scope1Emission − quotaAllocatedAmount − shortfallOffset}。
     * 未结算（配额为空）的报告不参与，因为它们还没有可比基准。
     */
    @AuditLog(module = "监管线索", action = "LIST_SHORTFALL", description = "监管线索 未履约清单")
    @GetMapping("/shortfalls")
    @PreAuthorize("hasAnyRole('THIRD_PARTY', 'ADMIN')")
    @Operation(summary = "查询未履约清单",
            description = "返回实排超出配额、且碳信用抵扣后仍有缺口的报告")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "查询成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    public ApiResponse<java.util.List<java.util.Map<String, Object>>> listShortfalls() {
        return ApiResponse.success(findingService.listShortfalls());
    }

    /**
     * 【业务功能】：由企业境况推断生成监管线索（REQ-R3-06）。
     *
     * <p><b>授权只给 ADMIN（D-02）：</b>生成线索是业务写操作。本控制器路径含
     * {@code findings}，而 {@code role-matrix-verify.mjs} 的白名单用**子串匹配**且已含
     * {@code '/findings'}——任何新增在这里的写端点都会被门禁**静默豁免**。
     * 门禁不会报警，但「THIRD_PARTY 没有任何业务写权限」这条原则会被破坏。
     * 因此这里把授权收窄到最窄的 {@code hasRole('ADMIN')}，而不是去改白名单。
     * THIRD_PARTY 侧只读结论 + 跳转线索列表（见前端 AiAssistantPanel）。</p>
     *
     * <p><b>不信任客户端（T-12-09）：</b>请求体只有 {@code enterpriseId}。
     * 服务端重新执行推断并自行判定风险，客户端无法用一个编造的
     * {@code isAnomaly=true} 让系统为假数据背书。</p>
     *
     * <p><b>错误码分层（T-12-25）：</b>企业存在性只在 service 判定一次（4001）。
     * 本方法**不 catch、不重包**上游的 4001 / 3004——原样透出，前端按码分流时行为一致。
     * 本层只新增一个码：{@code PARAM_ERROR(1001)}，语义是「推断成功但未命中风险」。</p>
     *
     * <p><b>周期口径：</b>{@code periodYear = 当前自然年}（观察周期 = 当前合规年度）。
     * 这与 D-01 的「缺口年份 = 下一年度」是两件事，不要在这里 +1。</p>
     */
    @PostMapping("/findings/from-inference")
    @PreAuthorize("hasRole('ADMIN')")
    @AuditLog(module = "监管线索", action = "CREATE_FROM_INFERENCE", description = "监管线索 由境况推断生成")
    @Operation(summary = "由企业境况推断生成线索",
            description = "服务端重新执行推断并判定风险，命中则落库；同企业同周期幂等")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "生成成功或返回既有线索"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "推断未命中风险 / 企业不存在 / 推断数据不足"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    public ApiResponse<RegulatoryFinding> createFromInference(
            @Valid @RequestBody CreateFromInferenceRequest request,
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser) {
        EnterpriseInferenceResponse inference =
                enterpriseInferenceService.inferEnterprise(request.enterpriseId(), currentUser);
        int periodYear = LocalDate.now().getYear();
        RegulatoryFinding finding = findingService
                .recordFromInference(request.enterpriseId(), inference, periodYear)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.PARAM_ERROR, "当前推断未命中风险，不生成监管线索"));
        return ApiResponse.success(finding);
    }

    /**
     * 处置说明请求体。
     */
    public record ResolveRequest(String note) {
    }

    /**
     * 生成线索请求体。
     *
     * <p><b>只有 enterpriseId。</b>绝不接收 {@code isAnomaly} / {@code complianceStatus} /
     * {@code severity}——风险数值与严重级由服务端裁决。</p>
     */
    public record CreateFromInferenceRequest(
            @NotNull(message = "企业ID不能为空") Long enterpriseId) {
    }
}