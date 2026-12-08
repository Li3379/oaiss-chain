package com.oaiss.chain.controller;

import com.oaiss.chain.dto.ApiResponse;
import com.oaiss.chain.exception.BlockchainException;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.BlockchainServicePort;
import com.oaiss.chain.service.CarbonService;
import com.oaiss.chain.service.SearchService;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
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
 *     区块、交易、账本口径与报告快照对企业一律不可见（Phase 8 D-02/D-06 收口）。
 * 【对应前端页面与路由】：
 *   - 区块链浏览器: views/admin/Blockchain.vue -> 路由: /enterprise/blockchain/browser（ADMIN/THIRD_PARTY）
 *   - 官网首页链状态: views/OfficialHome.vue -> 路由: /official-home
 *   - 管理员终审上链: views/admin/VerifyList.vue -> 路由: /admin/verify/list
 * 【调用前端 API 模块】：src/api/blockchain.ts
 * ==============================================================================
 */
@RestController
@RequestMapping("/blockchain")
@RequiredArgsConstructor
@Tag(name = "09. 区块链管理", description = "区块链状态查询、区块信息查询、链上交易记录查询")
@SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "构造器注入的是 Spring 单例服务 Bean，Lombok 持有引用是框架约定。")
public class BlockchainController {

    private final BlockchainServicePort blockchainService;
    private final CarbonService carbonService;
    private final SearchService searchService;

    /**
     * 【业务功能】：探活底层 Hyperledger Fabric 网络健康度（通道、节点状态、最新区块高度与智能合约版本）
     * 【对应前端页面】：views/admin/Blockchain.vue, views/OfficialHome.vue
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
     * 【对应前端页面】：views/admin/Blockchain.vue (/enterprise/blockchain/browser)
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
    public ApiResponse<String> queryBlock(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @PathVariable Long blockNumber) {
        searchService.assertActiveThirdPartyIfApplicable(currentUser);
        return ApiResponse.success(blockchainService.queryBlock(blockNumber));
    }

    /**
     * 【业务功能】：读回某份碳报告在链上的原始快照（链码 QueryReportHistory 最新一版）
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
        searchService.assertActiveThirdPartyIfApplicable(currentUser);
        String snapshot = carbonService.getReportChainSnapshot(currentUser, reportId);
        if (snapshot == null) {
            return ApiResponse.success(null, "链上无该报告的存证版本（库内有报告，链上无可归属记录）");
        }
        return ApiResponse.success(snapshot);
    }

    /**
     * 【业务功能】：分页查询链上所有碳报告存证与交易结算事务流水列表（支持多维可选过滤）
     * 【对应前端页面】：views/admin/Blockchain.vue (/enterprise/blockchain/browser)
     * 【对应前端API】：api/blockchain.ts -> getTransactions()
     * 【可见UI操作】：切换至“交易存证流”Tab查看与筛选链上交易记录
     */
    @AuditLog(module = "区块链", action = "查询链上交易列表", description = "区块链 查询链上交易列表")
    @GetMapping("/transactions")
    @Operation(summary = "查询链上交易列表", description = "分页查询区块链上的交易记录列表，支持按交易哈希、区块号、函数、状态与关键词筛选")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "成功获取交易列表"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasAnyRole('ADMIN', 'THIRD_PARTY')")
    public ApiResponse<Page<Map<String, Object>>> listTransactions(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @Parameter(description = "页码（从1开始）", example = "1") @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页大小", example = "20") @RequestParam(defaultValue = "20") Integer size,
            @Parameter(description = "按交易哈希精确/包含过滤") @RequestParam(required = false) String txHash,
            @Parameter(description = "按区块高度过滤") @RequestParam(required = false) Long blockNumber,
            @Parameter(description = "按链码函数或信封类型过滤") @RequestParam(required = false) String function,
            @Parameter(description = "按校验状态过滤（VALID / INVALID）") @RequestParam(required = false) String status,
            @Parameter(description = "按关键词过滤") @RequestParam(required = false) String keyword) {
        searchService.assertActiveThirdPartyIfApplicable(currentUser);
        String normTxHash = trimToNull(txHash);
        String normFunction = trimToNull(function);
        String normStatus = trimToNull(status);
        String normKeyword = trimToNull(keyword);
        if (normTxHash == null && blockNumber == null && normFunction == null
                && normStatus == null && normKeyword == null) {
            return ApiResponse.success(blockchainService.listTransactions(page, size));
        }
        return ApiResponse.success(blockchainService.listTransactions(
                page, size, normTxHash, blockNumber, normFunction, normStatus, normKeyword));
    }

    /**
     * 【业务功能】：按交易哈希查询单笔链上交易完整解码详情与数据库业务引用
     * 【对应前端页面】：components/ChainTxDetailDrawer.vue
     * 【对应前端API】：api/blockchain.ts -> getTransactionByHash()
     */
    @AuditLog(module = "区块链", action = "查询链上交易详情", description = "区块链 查询链上交易详情")
    @GetMapping("/transactions/{txHash}")
    @Operation(summary = "查询链上交易详情", description = "按交易哈希查询链上单笔交易完整解码细节，并关联本地数据库业务记录状态")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "成功获取交易详情（Mock 模式 data 为 null）"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "交易不存在（code 5004）或通道异常（code 5000）"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @Parameter(name = "txHash", description = "链上交易哈希", required = true)
    @PreAuthorize("hasAnyRole('ADMIN', 'THIRD_PARTY')")
    public ApiResponse<Map<String, Object>> getTransactionDetail(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @PathVariable String txHash) {
        searchService.assertActiveThirdPartyIfApplicable(currentUser);
        if (blockchainService.isMockMode()) {
            return ApiResponse.success(null, "当前为 Mock 模式（无真实账本），无法查询交易详情");
        }
        Map<String, Object> detail = blockchainService.queryTransactionByHash(txHash);
        if (detail == null) {
            throw BlockchainException.txQueryFailed(txHash, "链上未找到该交易");
        }
        return ApiResponse.success(searchService.enrichChainTxWithDbRef(currentUser, detail));
    }

    /**
     * 【业务功能】：获取链上账本口径汇总（物理区块数、链上交易数与数据库报告/交易对照口径）
     * 【对应前端页面】：views/admin/Blockchain.vue (/enterprise/blockchain/browser)
     * 【对应前端API】：api/blockchain.ts -> getLedgerSummary()
     */
    @AuditLog(module = "区块链", action = "获取链上账本口径汇总", description = "区块链 获取链上账本口径汇总")
    @GetMapping("/ledger-summary")
    @Operation(summary = "获取账本口径汇总", description = "返回链上区块与交易计数、按函数分类统计及数据库业务实体上链口径汇总")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "成功获取账本口径汇总"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasAnyRole('ADMIN', 'THIRD_PARTY')")
    public ApiResponse<Map<String, Object>> getLedgerSummary(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser) {
        searchService.assertActiveThirdPartyIfApplicable(currentUser);
        return ApiResponse.success(searchService.getChainLedgerSummary(currentUser));
    }

    /**
     * 【业务功能】：查询底层区块链最新打包生成的区块列表（出块高度、区块哈希、包含交易数）
     * 【对应前端页面】：views/admin/Blockchain.vue (/enterprise/blockchain/browser)
     * 【对应前端API】：api/blockchain.ts -> getLatestBlocks()
     * 【可见UI操作】：浏览器左侧“最新区块高度瀑布流”实时展示最新出块动态
     */
    @AuditLog(module = "区块链", action = "获取最新区块列表", description = "区块链 获取最新区块列表")
    @GetMapping("/blocks/latest")
    @Operation(summary = "获取最新区块列表", description = "获取区块链上最新的区块列表")
    @ApiResponses(value = {
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "成功获取区块列表"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "未授权访问"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "权限不足")
    })
    @SecurityRequirement(name = "Bearer Authentication")
    @PreAuthorize("hasAnyRole('ADMIN', 'THIRD_PARTY')")
    public ApiResponse<Page<Map<String, Object>>> listLatestBlocks(
            @Parameter(hidden = true) @AuthenticationPrincipal JwtUserDetails currentUser,
            @Parameter(description = "页码（从1开始）", example = "1") @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页大小", example = "20") @RequestParam(defaultValue = "20") Integer size) {
        searchService.assertActiveThirdPartyIfApplicable(currentUser);
        return ApiResponse.success(blockchainService.listLatestBlocks(page, size));
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
