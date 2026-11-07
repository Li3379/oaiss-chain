package com.oaiss.chain.controller;

import com.oaiss.chain.dto.AuctionOrderRequest;
import com.oaiss.chain.dto.AuctionOrderResponse;
import com.oaiss.chain.dto.AuctionMatchingStatusResponse;
import com.oaiss.chain.dto.ApiResponse;
import com.oaiss.chain.dto.MatchingResultResponse;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.AuctionMatchingScheduler;
import com.oaiss.chain.service.DoubleAuctionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import com.oaiss.chain.annotation.AuditLog;

/**
 * ==============================================================================
 * 【业务模块】：12. 碳配额双向连续竞价拍卖撮合引擎 (Double Auction Market)
 * 【服务角色】：企业用户 (ENTERPRISE)、系统管理员 (ADMIN)
 * 【对应前端页面与路由】：
 *   - 双向拍卖交易大厅: views/enterprise/TradingMarket.vue -> 路由: /enterprise/trading/market
 *   - 撮合控制台: views/admin/AuctionMatching.vue -> 路由: /admin/trading/matching
 *   - 订单管理页面: views/enterprise/OrdersManage.vue -> 路由: /enterprise/orders/manage
 *   - 企业数据综合大屏: views/enterprise/CompanyDashboard.vue -> 路由: /enterprise/company/dashboard
 * 【调用前端 API 模块】：src/api/auction.ts
 * 【撮合驱动】：
 *   - 主路径：AuctionMatchingScheduler 每 30 秒自动出清一轮（无需任何人工操作）
 *   - 兜底：本 Controller 的 POST /match，管理员在控制台点击【立即撮合】时调用
 * ==============================================================================
 */
@RestController
@RequestMapping("/auction")
@RequiredArgsConstructor
@Tag(name = "12. 双向拍卖管理", description = "碳配额双向拍卖挂单、撮合匹配、撮合结果查询")
public class DoubleAuctionController {

    private final DoubleAuctionService doubleAuctionService;
    private final AuctionMatchingScheduler auctionMatchingScheduler;

    /**
     * 【业务功能】：企业提交碳配额双向竞价买入挂单（买盘申报价与申购量）
     * 【对应前端页面】：views/enterprise/TradingMarket.vue (/enterprise/trading/market)
     * 【对应前端API】：api/auction.ts -> submitBuyOrder()
     * 【可见UI操作】：在“买入配额”面板输入最高买入限价与买入吨数后，点击【确认提交买单】按钮
     */
    @AuditLog(module = "双向拍卖", action = "PLACEBUYORDER", description = "双向拍卖 PLACEBUYORDER")
    @PostMapping("/buy")
    @Operation(summary = "提交买入挂单", description = "企业提交碳配额买入挂单，指定期望价格和数量，等待撮合匹配")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "挂单成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "挂单参数无效"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "非企业用户无法挂单")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasRole('ENTERPRISE')")
    public ApiResponse<AuctionOrderResponse> placeBuyOrder(
            @AuthenticationPrincipal JwtUserDetails currentUser,
            @Valid @RequestBody AuctionOrderRequest request) {
        return ApiResponse.success(doubleAuctionService.placeBuyOrder(currentUser, request));
    }

    /**
     * 【业务功能】：企业提交碳配额双向竞价卖出挂单（卖盘出让价与出让量）
     * 【对应前端页面】：views/enterprise/TradingMarket.vue (/enterprise/trading/market)
     * 【对应前端API】：api/auction.ts -> submitSellOrder()
     * 【可见UI操作】：在“卖出配额”面板输入最低出让限价与出让吨数后，点击【确认提交卖单】按钮
     */
    @AuditLog(module = "双向拍卖", action = "PLACESELLORDER", description = "双向拍卖 PLACESELLORDER")
    @PostMapping("/sell")
    @Operation(summary = "提交卖出挂单", description = "企业提交碳配额卖出挂单，指定期望价格和数量，等待撮合匹配")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "挂单成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "挂单参数无效或配额不足"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "非企业用户无法挂单")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasRole('ENTERPRISE')")
    public ApiResponse<AuctionOrderResponse> placeSellOrder(
            @AuthenticationPrincipal JwtUserDetails currentUser,
            @Valid @RequestBody AuctionOrderRequest request) {
        return ApiResponse.success(doubleAuctionService.placeSellOrder(currentUser, request));
    }

    /**
     * 【业务功能】：管理员手动立即触发一轮撮合出清（自动撮合的兜底与演示入口）
     * 【对应前端页面】：views/admin/AuctionMatching.vue (/admin/trading/matching)
     * 【对应前端API】：api/auction.ts -> executeMatching()
     * 【可见UI操作】：在撮合控制台点击【立即撮合】按钮
     * 【说明】：平台默认每 30 秒自动撮合一次（AuctionMatchingScheduler），本端点是
     *         "不必等待下一个周期，立刻出清一轮" 的手动补触发；与定时任务共享
     *         同一把 Redis 分布式锁，天然不会重复撮合。
     */
    @AuditLog(module = "双向拍卖", action = "EXECUTEMATCHING", description = "双向拍卖 EXECUTEMATCHING")
    @PostMapping("/match")
    @Operation(summary = "执行撮合", description = "手动立即执行一轮双向拍卖撮合。系统默认每 30 秒自动撮合，本接口用于无需等待周期的即时出清")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "撮合执行成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "仅管理员可执行撮合"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "另一轮撮合正在进行")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<List<MatchingResultResponse>> executeMatching() {
        return ApiResponse.success(doubleAuctionService.executeMatching());
    }

    /**
     * 【业务功能】：查询自动撮合运行态与当前盘口待撮合规模
     * 【对应前端页面】：views/admin/AuctionMatching.vue (/admin/trading/matching)
     * 【对应前端API】：api/auction.ts -> getMatchingStatus()
     * 【可见UI操作】：撮合控制台顶部状态条展示「自动撮合：每 30 秒」「买盘待撮合 N 单」
     */
    @GetMapping("/matching-status")
    @Operation(summary = "查询撮合运行态", description = "返回自动撮合开关、间隔、买卖盘待撮合挂单数与最近一次成交时间")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "查询成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "仅管理员可查询")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<AuctionMatchingStatusResponse> getMatchingStatus() {
        return ApiResponse.success(doubleAuctionService.getMatchingStatus(
                auctionMatchingScheduler.isAutoMatchingEnabled(),
                auctionMatchingScheduler.getIntervalMs()));
    }

    /**
     * 【业务功能】：管理员查询全平台撮合成交明细（不限本人）
     * 【对应前端页面】：views/admin/AuctionMatching.vue (/admin/trading/matching)
     * 【对应前端API】：api/auction.ts -> getAllMatchResults()
     * 【可见UI操作】：撮合控制台下方「全站成交明细」表格
     * 【说明】：企业侧 GET /auction/results 只返回与本人相关的成交；
     *         本端点返回全局，故单独授权 ADMIN，避免企业看到他人交易对手。
     */
    @GetMapping("/all-results")
    @Operation(summary = "查询全平台撮合结果", description = "管理员查询全平台撮合成交明细，用于撮合控制台监控")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "查询成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "仅管理员可查询")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<Page<MatchingResultResponse>> listAllMatchingResults(
            @Parameter(description = "页码（从1开始）", example = "1") @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页大小", example = "20") @RequestParam(defaultValue = "20") Integer size) {
        return ApiResponse.success(doubleAuctionService.listAllMatchingResults(page, size));
    }

    /**
     * 【业务功能】：查询当前拍卖市场的公开订单簿（买一至买五、卖一至卖五盘口深度）
     * 【对应前端页面】：views/enterprise/TradingMarket.vue (/enterprise/trading/market)
     * 【对应前端API】：api/auction.ts -> getAuctionOrders()
     * 【可见UI操作】：大厅实时渲染红绿盘口买卖档位深度图表与公开订单簿队列
     */
    @AuditLog(module = "双向拍卖", action = "LISTORDERS", description = "双向拍卖 LISTORDERS")
    @GetMapping("/orders")
    @Operation(summary = "查询挂单列表", description = "分页查询所有拍卖挂单，支持按方向和状态筛选")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "查询成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "参数无效"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasAnyRole('ADMIN', 'ENTERPRISE', 'REVIEWER', 'THIRD_PARTY')")
    public ApiResponse<Page<AuctionOrderResponse>> listOrders(
            @Parameter(description = "挂单方向：1-买入, 2-卖出", example = "1") @RequestParam(required = false) Integer direction,
            @Parameter(description = "挂单状态：0-待撮合, 1-已撮合, 2-已取消", example = "0") @RequestParam(required = false) Integer status,
            @Parameter(description = "页码（从1开始）", example = "1") @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页大小", example = "20") @RequestParam(defaultValue = "20") Integer size) {
        return ApiResponse.success(doubleAuctionService.listOrders(direction, status, page, size));
    }

    /**
     * 【业务功能】：查询当前登录企业提交的拍卖委托挂单列表与成交状态
     * 【对应前端页面】：views/enterprise/TradingMarket.vue (我的挂单Tab), views/enterprise/OrdersManage.vue
     * 【对应前端API】：api/auction.ts -> getMyOrders()
     * 【可见UI操作】：查看本人当前进行中与已出清的历史拍卖报单
     */
    @AuditLog(module = "双向拍卖", action = "LISTMYORDERS", description = "双向拍卖 LISTMYORDERS")
    @GetMapping("/my-orders")
    @Operation(summary = "查询我的挂单", description = "查询当前用户提交的所有拍卖挂单")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "查询成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    public ApiResponse<Page<AuctionOrderResponse>> listMyOrders(
            @AuthenticationPrincipal JwtUserDetails currentUser,
            @Parameter(description = "挂单方向：1-买入, 2-卖出", example = "1") @RequestParam(required = false) Integer direction,
            @Parameter(description = "挂单状态：0-待撮合, 1-已撮合, 2-已取消", example = "0") @RequestParam(required = false) Integer status,
            @Parameter(description = "页码（从1开始）", example = "1") @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页大小", example = "20") @RequestParam(defaultValue = "20") Integer size) {
        return ApiResponse.success(doubleAuctionService.listMyOrders(currentUser, direction, status, page, size));
    }

    /**
     * 【业务功能】：企业撤销本人未成交或部分成交的拍卖挂单，剩余未成交部分的冻结资产原路解冻
     * 【对应前端页面】：views/enterprise/TradingMarket.vue (/enterprise/trading/market) 我的挂单 Tab
     * 【对应前端API】：api/auction.ts -> cancelAuctionOrder()
     * 【可见UI操作】：在挂单列表操作列点击【撤单】按钮，确认后撤销该笔挂单
     * 【补充说明】：余量解冻口径与审计由 Service 与 @AuditLog 分别承担——
     *   解冻金额 = (挂单量 - 已成交量) × 单价（买）或 (挂单量 - 已成交量)（卖）；
     *   本端点只做接线，不含任何业务判断。
     */
    @AuditLog(module = "双向拍卖", action = "CANCELORDER", description = "双向拍卖 CANCELORDER")
    @PostMapping("/orders/{orderId}/cancel")
    @Operation(summary = "撤销挂单", description = "企业撤销本人未成交或部分成交的挂单，剩余未成交部分的冻结资产原路解冻")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "撤销成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "挂单状态不允许撤销"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "非企业用户或非本人挂单"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "挂单不存在")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasRole('ENTERPRISE')")
    public ApiResponse<AuctionOrderResponse> cancelOrder(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @Parameter(description = "挂单ID", required = true, example = "1") @PathVariable Long orderId) {
        return ApiResponse.success(doubleAuctionService.cancelOrder(currentUser, orderId));
    }

    /**
     * 【业务功能】：企业修改本人未成交/部分成交挂单的价格或数量，原子地撤销旧单并按新参数重挂
     * 【对应前端页面】：views/enterprise/TradingMarket.vue (/enterprise/trading/market) 我的挂单 Tab
     * 【对应前端API】：api/auction.ts -> amendAuctionOrder()
     * 【可见UI操作】：在挂单列表操作列点击【改单】按钮，在复用弹窗中改价/改量后提交
     * 【补充说明】：一个请求 = 一个事务，不接受前端分两步调用（先撤单再挂单会是两个事务，
     *   中途失败会留下「已撤销但没重新挂上」的半成品状态）。解冻口径、四道闸门与回滚
     *   全部由 Service 承担——本端点只做接线，不含任何业务判断。
     */
    @AuditLog(module = "双向拍卖", action = "AMENDORDER", description = "双向拍卖 AMENDORDER")
    @PutMapping("/orders/{orderId}")
    @Operation(summary = "修改挂单", description = "原子地撤销本人未成交挂单并按新价格/新数量重新挂单；冻结资产先解冻再按新参数冻结，任一步失败整体回滚")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "改单成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "参数无效或方向变更"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "非企业用户或非本人挂单"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "挂单不存在"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409", description = "另一轮撮合或撤单进行中")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasRole('ENTERPRISE')")
    public ApiResponse<AuctionOrderResponse> amendOrder(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @Parameter(description = "挂单ID", required = true, example = "1") @PathVariable Long orderId,
            @Valid @RequestBody AuctionOrderRequest request) {
        return ApiResponse.success(doubleAuctionService.amendOrder(currentUser, orderId, request));
    }

    /**
     * 【业务功能】：查询拍卖市场的历史撮合成交明细流水（出清价格、撮合成交量、成交时间）
     * 【对应前端页面】：views/enterprise/TradingMarket.vue (成交历史Tab)
     * 【对应前端API】：api/auction.ts -> getMatchResults()
     * 【可见UI操作】：查看拍卖市场近期撮合成功的成交流水记录
     */
    @AuditLog(module = "双向拍卖", action = "LISTMATCHINGRESULTS", description = "双向拍卖 LISTMATCHINGRESULTS")
    @GetMapping("/results")
    @Operation(summary = "查询撮合结果", description = "查询当前用户的撮合成交结果")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "查询成功"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    public ApiResponse<Page<MatchingResultResponse>> listMatchingResults(
            @AuthenticationPrincipal JwtUserDetails currentUser,
            @Parameter(description = "页码（从1开始）", example = "1") @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页大小", example = "20") @RequestParam(defaultValue = "20") Integer size) {
        return ApiResponse.success(doubleAuctionService.listMatchingResults(currentUser, page, size));
    }
}
