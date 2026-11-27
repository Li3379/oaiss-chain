package com.oaiss.chain.controller;

import com.oaiss.chain.dto.ApiResponse;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.BlockchainServicePort;
import com.oaiss.chain.service.CarbonService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import com.oaiss.chain.annotation.AuditLog;

/**
 * ==============================================================================
 * 【业务模块】：09. 超级账本（Hyperledger Fabric）区块链浏览器与存证溯源 (Blockchain Explorer)
 * 【服务角色】：系统管理员 (ADMIN)、第三方监管 (THIRD_PARTY)、审核员 (REVIEWER，仅报告快照)
 *   - 企业用户 (ENTERPRISE) 仅保留 GET /status（链可用性探活），
 *     区块、交易、报告快照对企业一律不可见（Phase 8 D-02/D-06 收口）。
 * 【对应前端页面与路由】：
 *   - 区块链浏览器: views/enterprise/Blockchain.vue -> 路由: /enterprise/blockchain/browser（ADMIN/THIRD_PARTY）
 *   - 官网首页链状态: views/OfficialHome.vue -> 路由: /official-home
 *   - 管理员终审上链: views/admin/VerifyList.vue -> 路由: /admin/verify/list
 * 【调用前端 API 模块】：src/api/blockchain.ts
 * ==============================================================================
 */
@RestController
@RequestMapping("/blockchain")
@RequiredArgsConstructor
@Tag(name = "09. 区块链管理", description = "区块链状态查询、区块信息查询、链上交易记录查询")
public class BlockchainController {

    private final BlockchainServicePort blockchainService;
    private final CarbonService carbonService;

    /**
     * 【业务功能】：探活底层 Hyperledger Fabric 网络健康度（通道、节点状态、最新区块高度与智能合约版本）
     * 【对应前端页面】：views/enterprise/Blockchain.vue, views/OfficialHome.vue
     * 【对应前端API】：api/blockchain.ts -> getStatus()
     * 【可见UI操作】：区块链浏览器顶部“网络状态监控卡片”及官网首页底层节点运行指示灯
     */
    @AuditLog(module = "区块链", action = "检查区块链连接状态", description = "区块链 检查区块链连接状态")
    @GetMapping("/status")
    @Operation(summary = "检查区块链连接状态", description = "检查与Hyperledger Fabric区块链网络的连接状态，返回网络名称、通道数量、节点状态等信息")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "成功获取区块链状态"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "500", description = "区块链连接异常")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasAnyRole('ADMIN', 'REVIEWER', 'ENTERPRISE', 'THIRD_PARTY')")
    public ApiResponse<Map<String, Object>> checkStatus() {
        return ApiResponse.success(blockchainService.checkConnection());
    }

    /**
     * 【业务功能】：根据区块高度（Block Number）查询具体区块的头哈希、前序哈希与完整交易列表
     * 【对应前端页面】：views/enterprise/Blockchain.vue (/enterprise/blockchain/browser)
     * 【对应前端API】：api/blockchain.ts -> queryBlock()
     * 【可见UI操作】：在检索框输入区块号或点击区块高度徽标，弹出区块详情对话框
     */
    @AuditLog(module = "区块链", action = "QUERYBLOCK", description = "区块链 QUERYBLOCK")
    @GetMapping("/block/{blockNumber}")
    @Operation(summary = "查询区块信息", description = "根据区块高度查询区块链上的区块详细信息，包括区块哈希、交易列表、时间戳等")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "成功获取区块信息"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "区块号无效"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "区块不存在")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @Parameter(name = "blockNumber", description = "区块高度/区块号", required = true, example = "1000")
    @PreAuthorize("hasAnyRole('ADMIN', 'THIRD_PARTY')")
    public ApiResponse<String> queryBlock(@PathVariable Long blockNumber) {
        return ApiResponse.success(blockchainService.queryBlock(blockNumber));
    }

    /**
     * 【业务功能】：读回某份碳报告在链上的原始快照（链码 QueryReportHistory 最新一版）
     * 【对应前端页面】：无（企业端「链上原始快照」折叠区已于 Phase 8 D-02 移除）
     * 【对应前端API】：无（管理端对账直接调用 Service，不经过本端点）
     * 【可见UI操作】：监管/审核/管理员按报告 ID 穿透核查链上记录
     *
     * <p>这是链上数据唯一对外可读的业务入口：区块/交易列表只回答「哪笔交易进了哪个块」，
     * 回答不了「这份报告的周期、三范围排放、签名长什么样」。数据本就在链上，
     * 此前没有任何端点能取回。</p>
     *
     * <p>Phase 8 CR-01：该端点返回的是原始账本快照（含 txHash、enterpriseId、签名），
     * 且没有归属校验，对 ENTERPRISE 开放等同于跨租户任意读取。企业端已无消费方，
     * 故授权收口为 ADMIN / REVIEWER / THIRD_PARTY。</p>
     *
     * <p><b>Phase 22 读回键修正（改前/改后）：</b>改前控制器把路径参数直接当链上键传给端口，
     * 只读数字键。写侧改为按 reportNo 写之后，新建报告的 {@code data} 恒为 {@code null}
     * （看起来像「链上无此记录」，实际链上有）；而 ids 6/7/8/12/13 这类只在数字键下有版本
     * 的存量报告读得到。改后改调 {@code CarbonService#getReportChainSnapshot}：
     * 先按数据库 ID 取报告、解析出 {@code (id, reportNo)}，再交给适配器跨键读取并按
     * reportNo 过滤归属。调用者仍只按数字 ID 寻址（不接受客户端传链上键），
     * {@code @PreAuthorize} 逐字未动，归属校验在服务层复用
     * {@code assertEnterpriseOwnsReport}。</p>
     *
     * <p><b>HTTP 契约（三种结局各自可分辨）：</b></p>
     * <ul>
     *   <li>读到了 → 200 + 快照 JSON（{@code data} 是被转义的 JSON 字符串，既有形态）；</li>
     *   <li>库内有报告、链上无可归属版本 → 200 + {@code data:null} + 明确文案
     *       「链上无该报告的存证版本」——不给出这句话，监管会把「没上过链」与「接口坏了」混起来；</li>
     *   <li>库内无此报告 → 业务错误码 {@code REPORT_NOT_FOUND}（与
     *       {@code GET /carbon/reports/{id}} 同语义），不再伪装成 {@code data:null}；</li>
     *   <li>链不可用 → 400 + code 5001。</li>
     * </ul>
     */
    @AuditLog(module = "区块链", action = "查询报告链上快照", description = "区块链 查询报告链上快照")
    @GetMapping("/report/{reportId}")
    @Operation(summary = "查询报告链上快照", description = "按数据库报告ID读回链上v2快照最新一版（reportNo 由服务端解析），用于与本地库对账核验")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "成功获取链上快照；库内有报告但链上无可归属版本时 data 为 null 且 message 明确说明"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "链不可用或链上记录无法解析（code 5001）"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "库内无此报告（业务码 REPORT_NOT_FOUND，HTTP 仍是 200 信封）")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @Parameter(name = "reportId", description = "数据库报告ID", required = true, example = "1")
    @PreAuthorize("hasAnyRole('ADMIN', 'REVIEWER', 'THIRD_PARTY')")
    public ApiResponse<String> queryReportSnapshot(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @PathVariable Long reportId) {
        String snapshot = carbonService.getReportChainSnapshot(currentUser, reportId);
        if (snapshot == null) {
            // 「库内有报告、链上无可归属版本」必须给出一句明确结论：
            // 只回 200 + 空 data，监管无法判断是「从没上链」还是「读取坏了」。
            return ApiResponse.success(null, "链上无该报告的存证版本（库内有报告，链上无可归属记录）");
        }
        return ApiResponse.success(snapshot);
    }

    /**
     * 【业务功能】：分页查询链上所有碳报告存证与交易结算事务流水列表
     * 【对应前端页面】：views/enterprise/Blockchain.vue (/enterprise/blockchain/browser)
     * 【对应前端API】：api/blockchain.ts -> getTransactions()
     * 【可见UI操作】：切换至“交易存证流”Tab查看全网提交上链的交易ID、发起方及时间戳
     */
    @AuditLog(module = "区块链", action = "查询链上交易列表", description = "区块链 查询链上交易列表")
    @GetMapping("/transactions")
    @Operation(summary = "查询链上交易列表", description = "分页查询区块链上的交易记录列表")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "成功获取交易列表"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasAnyRole('ADMIN', 'THIRD_PARTY')")
    public ApiResponse<Page<Map<String, Object>>> listTransactions(
            @Parameter(description = "页码（从1开始）", example = "1") @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页大小", example = "20") @RequestParam(defaultValue = "20") Integer size) {
        return ApiResponse.success(blockchainService.listTransactions(page, size));
    }

    /**
     * 【业务功能】：查询底层区块链最新打包生成的区块列表（出块高度、区块哈希、包含交易数）
     * 【对应前端页面】：views/enterprise/Blockchain.vue (/enterprise/blockchain/browser)
     * 【对应前端API】：api/blockchain.ts -> getLatestBlocks()
     * 【可见UI操作】：浏览器左侧“最新区块高度瀑布流”实时展示最新出块动态
     */
    @AuditLog(module = "区块链", action = "获取最新区块列表", description = "区块链 获取最新区块列表")
    @GetMapping("/blocks/latest")
    @Operation(summary = "获取最新区块列表", description = "获取区块链上最新的区块列表")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "成功获取区块列表"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasAnyRole('ADMIN', 'THIRD_PARTY')")
    public ApiResponse<Page<Map<String, Object>>> listLatestBlocks(
            @Parameter(description = "页码（从1开始）", example = "1") @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页大小", example = "20") @RequestParam(defaultValue = "20") Integer size) {
        return ApiResponse.success(blockchainService.listLatestBlocks(page, size));
    }
}
