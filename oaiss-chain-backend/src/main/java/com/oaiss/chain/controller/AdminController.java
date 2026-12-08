package com.oaiss.chain.controller;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.constant.ErrorMessage;
import com.oaiss.chain.dto.ApiResponse;
import com.oaiss.chain.dto.EnterpriseAdmissionIssueRequest;
import com.oaiss.chain.entity.AccountPermissionList;
import com.oaiss.chain.entity.EnterpriseQualification;
import com.oaiss.chain.entity.OperationLog;
import com.oaiss.chain.entity.ReviewerQualification;
import com.oaiss.chain.entity.User;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.repository.AccountPermissionListRepository;
import com.oaiss.chain.repository.OperationLogRepository;
import com.oaiss.chain.repository.UserRepository;
import com.oaiss.chain.security.JwtUserDetails;
import com.oaiss.chain.service.AdminUserService;
import com.oaiss.chain.dto.CreditScoreResponse;
import com.oaiss.chain.service.CreditScoreService;
import com.oaiss.chain.service.ChainReconciliationService;
import com.oaiss.chain.service.EnterpriseQualificationService;
import com.oaiss.chain.service.ReviewerQualificationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.prepost.PreAuthorize;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import com.oaiss.chain.annotation.AuditLog;

/**
 * ==============================================================================
 * 【业务模块】：16. 系统管理与资质证书管控 (Admin Governance & Certification)
 * 【服务角色】：系统管理员 (ADMIN)
 * 【对应前端页面与路由】：
 *   - 用户管理页面: views/admin/SystemUsers.vue -> 路由: /admin/system/users
 *   - 证书管理页面: views/admin/CertificateManage.vue -> 路由: /admin/certificates
 *   - 统计数据大盘: views/admin/DataStatistics.vue -> 路由: /admin/data/statistics
 *   - 系统配置中心: views/admin/SystemConfig.vue -> 路由: /admin/system/config
 * 【调用前端 API 模块】：src/api/admin.ts
 * ==============================================================================
 */
@RestController
@RequestMapping("/admin")
@RequiredArgsConstructor
@Tag(name = "16. 管理后台", description = "管理员后台管理接口，包括用户管理、系统监控、数据统计等")
@PreAuthorize("hasRole('ADMIN')")
@SuppressFBWarnings(
        value = "EI_EXPOSE_REP2",
        justification = "构造器注入的是 Spring 单例服务与仓储 Bean，Lombok 持有引用是框架约定。")
public class AdminController {

    private final UserRepository userRepository;
    private final AccountPermissionListRepository permissionRepository;
    private final OperationLogRepository operationLogRepository;
    private final EnterpriseQualificationService enterpriseQualificationService;
    private final ReviewerQualificationService reviewerQualificationService;
    private final AdminUserService adminUserService;
    private final CreditScoreService creditScoreService;
    private final ChainReconciliationService chainReconciliationService;
    private final com.oaiss.chain.service.IndustryBenchmarkService industryBenchmarkService;

    /**
     * 系统配置页展示的三项真实运行配置。
     *
     * <p>为什么用标量注入而不是配置属性类：后者的唯一注册点由 {@code @Profile("fabric")}
     * 门控，本控制器无 profile 限制，构造注入会让所有非 fabric profile（含默认 local 与
     * 测试的 test）启动失败。标量注入读的是同一批配置键，且不引入 profile 专属依赖。</p>
     */
    @Value("${app.security.captcha.enabled:true}")
    private boolean captchaEnabled = true;

    @Value("${spring.servlet.multipart.max-file-size:50MB}")
    private String maxUploadSize = "50MB";

    @Value("${fabric.enabled:false}")
    private boolean fabricEnabled = false;

    /**
     * 【业务功能】：分页多条件查询系统全量用户列表（支持按角色、启用状态、用户名检索）
     * 【对应前端页面】：views/admin/SystemUsers.vue (/admin/system/users)
     * 【对应前端API】：api/admin.ts -> getUserList()
     * 【可见UI操作】：进入用户管理页面加载用户表格，或在顶部筛选栏按角色/状态过滤
     */
    @AuditLog(module = "系统管理", action = "查询用户列表", description = "系统管理 查询用户列表")
    @GetMapping("/users")
    @Operation(
        summary = "查询用户列表", 
        description = "分页查询系统用户列表。支持按用户类型、状态筛选。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "200", 
            description = "查询成功"
        ),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "403", 
            description = "无权限，仅管理员可访问"
        )
    })
    public ApiResponse<Page<User>> listUsers(
            @Parameter(description = "用户类型筛选 (1-企业, 2-审核员, 3-第三方, 4-管理员)", example = "1")
            @RequestParam(required = false) Integer userType,
            @Parameter(description = "状态筛选 (0-禁用, 1-启用)", example = "1")
            @RequestParam(required = false) Integer status,
            @Parameter(description = "用户名关键词模糊检索", example = "enterprise")
            @RequestParam(required = false) String keyword,
            @Parameter(description = "页码，从1开始", example = "1")
            @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页数量", example = "10")
            @RequestParam(defaultValue = "10") Integer size) {

        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));

        Page<User> users;
        if (keyword != null && !keyword.isBlank()) {
            users = userRepository.searchUsers(keyword.trim(), userType, status, pageable);
        } else if (userType != null) {
            users = userRepository.findByUserTypeAndDeletedFalse(userType, pageable);
        } else if (status != null) {
            users = userRepository.findByStatusAndDeletedFalse(status, pageable);
        } else {
            users = userRepository.findByDeletedFalse(pageable);
        }

        return ApiResponse.success(users);
    }

    /**
     * 【业务功能】：启用或禁用系统用户账号（安全管控与账号冻结）
     * 【对应前端页面】：views/admin/SystemUsers.vue (/admin/system/users)
     * 【对应前端API】：api/admin.ts -> updateUserStatus()
     * 【可见UI操作】：在用户表格操作列点击【禁用】或【启用】开关，弹出确认框后提交
     */
    @AuditLog(module = "系统管理", action = "更新用户状态", description = "系统管理 更新用户状态")
    @PutMapping("/users/{userId}/status")
    @Operation(
        summary = "更新用户状态", 
        description = "启用或禁用指定用户账号。禁用后用户将无法登录系统。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "200", 
            description = "更新成功"
        ),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "403", 
            description = "无权限"
        ),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "404", 
            description = "用户不存在"
        )
    })
    public ApiResponse<Void> updateUserStatus(
            @Parameter(description = "用户ID", required = true, example = "1")
            @PathVariable Long userId,
            @Parameter(description = "目标状态 (0-禁用, 1-启用)", required = true, example = "1")
            @RequestParam Integer status,
            @AuthenticationPrincipal JwtUserDetails currentUser) {

        // 防止管理员禁用自己的账号
        if (currentUser != null && currentUser.getUserId().equals(userId) && status == 0) {
            throw new BusinessException(ErrorCode.CANNOT_DISABLE_SELF, ErrorMessage.CANNOT_DISABLE_SELF);
        }

        User user = userRepository.findByIdAndDeletedFalse(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND, "用户不存在"));

        user.setStatus(status);
        userRepository.save(user);

        return ApiResponse.success();
    }

    /**
     * 【业务功能】：获取管理后台仪表板的总体用户数与活跃用户数
     * 【对应前端页面】：views/admin/DataStatistics.vue (/admin/data/statistics)
     * 【对应前端API】：api/admin.ts -> getDashboard()
     * 【可见UI操作】：进入数据大屏自动加载顶部统计数字卡片
     */
    @AuditLog(module = "系统管理", action = "获取仪表板数据", description = "系统管理 获取仪表板数据")
    @GetMapping("/dashboard")
    @Operation(
        summary = "获取仪表板数据", 
        description = "获取管理后台仪表板的统计数据，包括用户数、活跃用户等。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "200", 
            description = "获取成功"
        ),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "403", 
            description = "无权限"
        )
    })
    public ApiResponse<java.util.Map<String, Object>> getDashboard() {
        java.util.Map<String, Object> dashboard = new java.util.HashMap<>();
        dashboard.put("totalUsers", userRepository.count());
        dashboard.put("activeUsers", userRepository.findByDeletedFalse(
                PageRequest.of(0, 1)).getTotalElements());
        return ApiResponse.success(dashboard);
    }

    /**
     * 【业务功能】：获取系统用户角色构成统计与各组织类型宏观分布指标
     * 【对应前端页面】：views/admin/DataStatistics.vue (/admin/data/statistics)
     * 【对应前端API】：api/admin.ts -> getStatistics()
     * 【可见UI操作】：大屏中心区域渲染“用户角色构成饼图”与各项组织统计卡片
     */
    @AuditLog(module = "系统管理", action = "获取系统统计数据", description = "系统管理 获取系统统计数据")
    @GetMapping("/statistics")
    @Operation(
        summary = "获取系统统计数据", 
        description = "获取系统运营统计数据，包括各类型用户数量、注册趋势等。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
        @io.swagger.v3.oas.annotations.responses.ApiResponse(
            responseCode = "200", 
            description = "获取成功"
        )
    })
    public ApiResponse<java.util.Map<String, Object>> getStatistics() {
        java.util.Map<String, Object> statistics = new java.util.HashMap<>();
        
        // 用户统计
        statistics.put("totalUsers", userRepository.count());
        statistics.put("enterpriseCount", userRepository.findByUserTypeAndDeletedFalse(1, PageRequest.of(0, 1)).getTotalElements());
        statistics.put("reviewerCount", userRepository.findByUserTypeAndDeletedFalse(2, PageRequest.of(0, 1)).getTotalElements());
        statistics.put("thirdPartyCount", userRepository.findByUserTypeAndDeletedFalse(3, PageRequest.of(0, 1)).getTotalElements());
        
        return ApiResponse.success(statistics);
    }

    /**
     * 【业务功能】：获取平台基础运行配置与参数（区块链开启状态、上传上限、验证码开关）
     * 【对应前端页面】：views/admin/SystemConfig.vue (/admin/system/config)
     * 【对应前端API】：api/admin.ts -> getConfig()
     * 【可见UI操作】：进入系统配置页面展示当前只读参数列表
     *
     * <p>三项均为后端运行中的真实配置，不是展示用常量。会话超时一项已移除：
     * 项目没有真实的 Spring session 超时配置，展示编造值属缺陷（Phase 14 / D-14-02）。</p>
     */
    @AuditLog(module = "系统管理", action = "获取系统配置", description = "系统管理 获取系统配置")
    @GetMapping("/config")
    @Operation(
        summary = "获取系统配置",
        description = "获取系统运行配置参数。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "获取成功"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限")
    })
    public ApiResponse<java.util.Map<String, Object>> getConfig() {
        java.util.Map<String, Object> config = new java.util.HashMap<>();
        // 三项均为后端运行中的真实配置，不是展示用常量：
        // - enableCaptcha 与 AuthService 读同一个键 app.security.captcha.enabled
        // - maxUploadSize 直读 spring.servlet.multipart.max-file-size
        // - enableBlockChain 直读 fabric.enabled
        // 会话超时、系统名称、版本号三项已移除：项目没有对应的真实配置源，
        // 展示编造值属缺陷（Phase 14 / D-14-02）。
        config.put("maxUploadSize", maxUploadSize);
        config.put("enableCaptcha", captchaEnabled);
        config.put("enableBlockChain", fabricEnabled);
        return ApiResponse.success(config);
    }

    /**
     * 【业务功能】：查询系统权限清单列表与角色访问控制规则定义
     * 【对应前端页面】：views/admin/SystemConfig.vue (/admin/system/config)
     * 【对应前端API】：api/admin.ts -> getPermissions()
     * 【可见UI操作】：系统配置页面切换至“权限矩阵与安全策略”Tab查看
     */
    @AuditLog(module = "系统管理", action = "GETPERMISSIONS", description = "系统管理 GETPERMISSIONS")
    @GetMapping("/permissions")
    @Operation(
        summary = "获取权限列表",
        description = "获取系统所有权限定义列表。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "获取成功"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限")
    })
    public ApiResponse<java.util.List<AccountPermissionList>> getPermissions() {
        java.util.List<AccountPermissionList> permissions = permissionRepository.findByDeletedFalseOrderBySortOrderAsc();
        return ApiResponse.success(permissions);
    }

    /**
     * 【业务功能】：查询平台操作审计日志（分页）
     * 【对应前端页面】：views/admin/SystemConfig.vue 审计日志 Tab
     * 【对应前端API】：api/admin.ts -> getAuditLogs()
     * 【可见UI操作】：管理员按用户/模块/时间范围检索全站操作留痕
     *
     * <p><b>为什么需要这个端点</b>：全仓 179 处 {@code @AuditLog} 一直在往
     * {@code operation_log} 表写入，但此前**没有任何读取入口**——
     * 审计数据只进不出，既无法被监管查阅，也没有任何归档策略。
     * 本端点让这批数据第一次可被消费。
     *
     * <p>四个过滤条件全部可选：不传则返回最近 100 条。
     */
    @AuditLog(module = "系统管理", action = "GETAUDITLOGS", description = "系统管理 GETAUDITLOGS")
    @GetMapping("/audit-logs")
    @Operation(
        summary = "查询操作审计日志",
        description = "按用户、模块、时间范围分页查询平台操作留痕。参数均可选。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "查询成功"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限")
    })
    public ApiResponse<Page<OperationLog>> getAuditLogs(
            @Parameter(description = "操作人用户 ID") @RequestParam(required = false) Long userId,
            @Parameter(description = "业务模块名") @RequestParam(required = false) String module,
            @Parameter(description = "开始时间 ISO-8601，如 2026-11-01T00:00:00")
            @RequestParam(required = false)
            @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME)
            java.time.LocalDateTime startTime,
            @Parameter(description = "结束时间 ISO-8601")
            @RequestParam(required = false)
            @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME)
            java.time.LocalDateTime endTime,
            @Parameter(description = "页码，从 1 起") @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页条数") @RequestParam(defaultValue = "20") Integer size) {

        // 与全站分页约定一致：接口页码从 1 起，Spring Data 从 0 起。
        // 曾误用 sanitizePageSize（它校验的是「每页条数」）当页码，导致 page=1 实际请求第二页。
        int safePage = Math.max(page == null ? 1 : page, 1);
        int safeSize = Math.min(Math.max(size == null ? 20 : size, 1), 200);
        Pageable pageable = PageRequest.of(safePage - 1, safeSize, Sort.by(Sort.Direction.DESC, "createdAt"));

        Page<OperationLog> result;
        if (userId != null && startTime != null && endTime != null) {
            result = operationLogRepository.findByUserIdAndCreatedAtBetween(userId, startTime, endTime, pageable);
        } else if (startTime != null && endTime != null) {
            result = operationLogRepository.findByCreatedAtBetween(startTime, endTime, pageable);
        } else if (userId != null) {
            result = operationLogRepository.findByUserIdAndDeletedFalse(userId, pageable);
        } else if (module != null && !module.isBlank()) {
            result = operationLogRepository.findByModuleAndDeletedFalse(module, pageable);
        } else {
            result = operationLogRepository.findByDeletedFalse(pageable);
        }
        return ApiResponse.success(result);
    }

    // ==================== 企业准入证书管理 ====================

    /**
     * 【业务功能】：审核并向合规排碳企业正式签发市场准入证书
     * 【对应前端页面】：views/admin/CertificateManage.vue (/admin/certificates)
     * 【对应前端API】：api/admin.ts -> issueEnterpriseAdmission()
     * 【可见UI操作】：在企业准入列表操作列点击【签发准入证书】按钮
     *
     * <p>请求体可选：{@code {"enterpriseCategory":"POWER_GEN"|"POWER_GRID"}}。
     * 类别随签发一并写入企业档案（D-20-01）；缺省（不传请求体或类别为 null）
     * 时保持企业原有类别不变，存量调用方行为逐字不变。</p>
     */
    @AuditLog(module = "系统管理", action = "ISSUEADMISSION", description = "系统管理 ISSUEADMISSION")
    @PostMapping("/enterprise-admission/{enterpriseId}/issue")
    @Operation(
        summary = "签发企业准入证书",
        description = "为指定企业签发准入证书。同一企业已有有效证书时拒绝重复签发。"
                + "可选请求体可同时指定企业类别（POWER_GEN / POWER_GRID）；缺省时不改动原有类别。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "签发成功"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "企业不存在"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "已有有效证书或企业类别非法")
    })
    public ApiResponse<EnterpriseQualification> issueAdmission(
            @Parameter(description = "企业ID", required = true, example = "1")
            @PathVariable Long enterpriseId,
            @Parameter(description = "可选的签发请求体，仅承载企业类别")
            @RequestBody(required = false) EnterpriseAdmissionIssueRequest request) {
        String enterpriseCategory = request == null ? null : request.getEnterpriseCategory();
        EnterpriseQualification admission =
                enterpriseQualificationService.issueCertificate(enterpriseId, enterpriseCategory);
        return ApiResponse.success(admission);
    }

    /**
     * 【业务功能】：吊销或作废违规/退出市场的企业准入资格证书
     * 【对应前端页面】：views/admin/CertificateManage.vue (/admin/certificates)
     * 【对应前端API】：api/admin.ts -> revokeEnterpriseAdmission()
     * 【可见UI操作】：在企业准入列表操作列点击【吊销证书】按钮并二次确认
     */
    @AuditLog(module = "系统管理", action = "REVOKEADMISSION", description = "系统管理 REVOKEADMISSION")
    @DeleteMapping("/enterprise-admission/{enterpriseId}")
    @Operation(
        summary = "吊销企业准入证书",
        description = "吊销指定企业的有效准入证书。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "吊销成功"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "无有效证书")
    })
    public ApiResponse<Void> revokeAdmission(
            @Parameter(description = "企业ID", required = true, example = "1")
            @PathVariable Long enterpriseId,
            @Parameter(description = "吊销原因（可选，二次确认框可填写，最长200字）", example = "连续三期报告数据不合规")
            @RequestParam(required = false) String reason) {
        enterpriseQualificationService.revokeCertificate(enterpriseId, reason);
        return ApiResponse.success();
    }

    /**
     * 【业务功能】：分页查询企业准入资格证书列表（Enterprise Admission）
     * 【对应前端页面】：views/admin/CertificateManage.vue (/admin/certificates)
     * 【对应前端API】：api/admin.ts -> getEnterpriseAdmissionList()
     * 【可见UI操作】：证书管理页面“企业准入资质”Tab加载表格
     */
    @AuditLog(module = "系统管理", action = "LISTADMISSIONS", description = "系统管理 LISTADMISSIONS")
    @GetMapping("/enterprise-admission")
    @Operation(
        summary = "查询准入证书列表",
        description = "分页查询企业准入证书列表。支持按状态筛选。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "查询成功"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限")
    })
    public ApiResponse<Page<EnterpriseQualification>> listAdmissions(
            @Parameter(description = "状态筛选 (1-有效, 2-已吊销)", example = "1")
            @RequestParam(required = false) Integer status,
            @Parameter(description = "页码，从1开始", example = "1")
            @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页数量", example = "10")
            @RequestParam(defaultValue = "10") Integer size) {
        Page<EnterpriseQualification> admissions = enterpriseQualificationService.listCertificates(status, page, size);
        return ApiResponse.success(admissions);
    }

    // ==================== 审核员资格证管理 ====================

    /**
     * 【业务功能】：向通过资质考核的核查员签发专业执业资格证书
     * 【对应前端页面】：views/admin/CertificateManage.vue (/admin/certificates)
     * 【对应前端API】：api/admin.ts -> issueReviewerQualification()
     * 【可见UI操作】：在审核员资格列表操作列点击【签发资格证】按钮
     */
    @AuditLog(module = "系统管理", action = "ISSUEQUALIFICATION", description = "系统管理 ISSUEQUALIFICATION")
    @PostMapping("/reviewer-qualification/{reviewerId}/issue")
    @Operation(
        summary = "签发审核员资格证",
        description = "为指定审核员签发资格证。同一审核员已有有效资格证时拒绝重复签发。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "签发成功"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400", description = "已有有效资格证")
    })
    public ApiResponse<ReviewerQualification> issueQualification(
            @Parameter(description = "审核员ID", required = true, example = "1")
            @PathVariable Long reviewerId) {
        ReviewerQualification qualification = reviewerQualificationService.issueCertificate(reviewerId);
        return ApiResponse.success(qualification);
    }

    /**
     * 【业务功能】：吊销或废止违规审核员的专业执业资格证书
     * 【对应前端页面】：views/admin/CertificateManage.vue (/admin/certificates)
     * 【对应前端API】：api/admin.ts -> revokeReviewerQualification()
     * 【可见UI操作】：在审核员资格列表操作列点击【吊销资质】按钮并二次确认
     */
    @AuditLog(module = "系统管理", action = "REVOKEQUALIFICATION", description = "系统管理 REVOKEQUALIFICATION")
    @DeleteMapping("/reviewer-qualification/{reviewerId}")
    @Operation(
        summary = "吊销审核员资格证",
        description = "吊销指定审核员的有效资格证。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "吊销成功"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404", description = "无有效资格证")
    })
    public ApiResponse<Void> revokeQualification(
            @Parameter(description = "审核员ID", required = true, example = "1")
            @PathVariable Long reviewerId,
            @Parameter(description = "吊销原因（可选，二次确认框可填写，最长200字）", example = "审核过程存在利益冲突")
            @RequestParam(required = false) String reason) {
        reviewerQualificationService.revokeCertificate(reviewerId, reason);
        return ApiResponse.success();
    }

    /**
     * 【业务功能】：分页查询第三方审核员专业执业资格证书列表（Reviewer Qualification）
     * 【对应前端页面】：views/admin/CertificateManage.vue (/admin/certificates)
     * 【对应前端API】：api/admin.ts -> getReviewerQualificationList()
     * 【可见UI操作】：证书管理页面“审核员执业资格”Tab加载表格
     */
    @AuditLog(module = "系统管理", action = "LISTQUALIFICATIONS", description = "系统管理 LISTQUALIFICATIONS")
    @GetMapping("/reviewer-qualification")
    @Operation(
        summary = "查询审核员资格证列表",
        description = "分页查询审核员资格证列表。支持按状态筛选。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    @ApiResponses(value = {
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "查询成功"),
        @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403", description = "无权限")
    })
    public ApiResponse<Page<ReviewerQualification>> listQualifications(
            @Parameter(description = "状态筛选 (1-有效, 2-已吊销)", example = "1")
            @RequestParam(required = false) Integer status,
            @Parameter(description = "页码，从1开始", example = "1")
            @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页数量", example = "10")
            @RequestParam(defaultValue = "10") Integer size) {
        Page<ReviewerQualification> qualifications = reviewerQualificationService.listCertificates(status, page, size);
        return ApiResponse.success(qualifications);
    }

    // ==================== 用户创建与软删除 (TDD GREEN) ====================

    /**
     * 【业务功能】：管理员创建用户账号（审核员等无法自助注册的角色由此通道开通）
     * 【对应前端页面】：views/admin/SystemUsers.vue (/admin/system/users)
     * 【对应前端API】：api/admin.ts -> createUser()
     * 【可见UI操作】：点击【新增用户】按钮，在弹窗表单中录入账号信息提交
     * 【需求依据】：docs/raw 01 §3.4.1 用户管理(A级)；审核员/管理员禁止自助注册，创建通道唯一
     */
    @AuditLog(module = "系统管理", action = "创建用户", description = "系统管理 创建用户")
    @PostMapping("/users")
    @Operation(
        summary = "创建用户",
        description = "管理员创建用户账号。允许 1-企业/2-审核员/3-第三方监管；禁止创建管理员(4)。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    public ApiResponse<User> createUser(@org.springframework.validation.annotation.Validated @RequestBody com.oaiss.chain.dto.AdminCreateUserRequest request) {
        return ApiResponse.success(adminUserService.createUser(request));
    }

    /**
     * 【业务功能】：管理员删除用户（软删除=下线语义，对应原始需求「信誉分不足用户暂时退出系统」）
     * 【对应前端页面】：views/admin/SystemUsers.vue (/admin/system/users)
     * 【对应前端API】：api/admin.ts -> deleteUser()
     * 【可见UI操作】：在用户表格操作列点击【删除】按钮，二次确认后提交
     * 【守卫】：不可删除自己；不可删除管理员账号；不存在/已删除统一 404 语义
     */
    @AuditLog(module = "系统管理", action = "删除用户", description = "系统管理 删除用户")
    @DeleteMapping("/users/{userId}")
    @Operation(
        summary = "删除用户",
        description = "软删除用户：deleted=true + status=0 + 吊销全部会话。不可删除自己与管理员账号。",
        security = @SecurityRequirement(name = "Bearer Authentication")
    )
    public ApiResponse<Void> deleteUser(
            @Parameter(description = "用户ID", required = true, example = "7")
            @PathVariable Long userId,
            @AuthenticationPrincipal JwtUserDetails currentUser) {

        if (currentUser != null && currentUser.getUserId().equals(userId)) {
            throw new BusinessException(ErrorCode.CANNOT_DELETE_SELF, ErrorMessage.CANNOT_DELETE_SELF);
        }

        adminUserService.deleteUser(userId);
        return ApiResponse.success();
    }

    // ==================== 下市处罚 (R-03) ====================

    /**
     * 下市处罚：暂停企业碳交易资格直至恢复上市（区别于禁登录）。
     * raw 03 L1098 + 01 L609；权限仅 ADMIN；delisted 独立字段不被阈值自动启停覆盖。
     */
    @AuditLog(module = "系统管理", action = "下市处罚", description = "系统管理 下市处罚")
    @PostMapping("/users/{userId}/delist")
    @Operation(
        summary = "下市处罚",
        description = "delisted=true + ADMIN_DELIST 留痕。重复下市返回 400/2017。",
        security = @SecurityRequirement(name = "Bearer Authentication"))
    public ApiResponse<CreditScoreResponse> delistUser(
            @Parameter(description = "目标用户ID（须为企业用户）", required = true, example = "7")
            @PathVariable Long userId,
            @AuthenticationPrincipal JwtUserDetails currentUser) {
        Long operatorId = currentUser != null ? currentUser.getUserId() : null;
        return ApiResponse.success(creditScoreService.delistEnterpriseByUser(userId, operatorId));
    }

    /** 恢复上市：解除下市处罚，delisted 复位并留痕 ADMIN_REPEAL 事件。 */
    @AuditLog(module = "系统管理", action = "恢复上市", description = "系统管理 恢复上市")
    @DeleteMapping("/users/{userId}/delist")
    @Operation(
        summary = "恢复上市",
        description = "delisted=false + ADMIN_REPEAL 留痕。未下市时返回 400/2017。",
        security = @SecurityRequirement(name = "Bearer Authentication"))
    public ApiResponse<CreditScoreResponse> restoreUser(
            @Parameter(description = "目标用户ID", required = true, example = "7")
            @PathVariable Long userId,
            @AuthenticationPrincipal JwtUserDetails currentUser) {
        Long operatorId = currentUser != null ? currentUser.getUserId() : null;
        return ApiResponse.success(creditScoreService.restoreEnterpriseByUser(userId, operatorId));
    }

    /**
     * 这个端点把链上事实读回来比对，是「还原」唯一可行的前置。</p>
     */
    @AuditLog(module = "系统管理", action = "链上对账", description = "系统管理 链上对账")
    @GetMapping("/blockchain/reconciliation")
    @Operation(summary = "链上对账", description = "比对本地已上链报告或交易与链上快照，输出差异分类与明细")
    public ApiResponse<ChainReconciliationService.ReconciliationResult> reconcileChain(
            @Parameter(description = "页码（从1开始）", example = "1") @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页数量", example = "10") @RequestParam(defaultValue = "10") Integer size,
            @Parameter(description = "对账实体类型（REPORT / TRADE）", example = "REPORT")
            @RequestParam(required = false, defaultValue = "REPORT") String entityType,
            @Parameter(description = "对账分类状态筛选", example = "CONTENT_MISMATCH")
            @RequestParam(required = false) String status,
            @Parameter(description = "关键词筛选（业务编号 / 交易哈希）")
            @RequestParam(required = false) String keyword) {
        String normType = trimToNull(entityType);
        String normStatus = trimToNull(status);
        String normKeyword = trimToNull(keyword);
        if ((normType == null || "REPORT".equalsIgnoreCase(normType))
                && normStatus == null
                && normKeyword == null) {
            return ApiResponse.success(chainReconciliationService.reconcile(page, size));
        }
        return ApiResponse.success(
                chainReconciliationService.reconcile(page, size, normType, normStatus, normKeyword));
    }

    /**
     * 【业务功能】：标记历史 Mock 脏数据（{@code tx_mock_*} 哈希：本地记了上链、链上从未写入）
     * 【对应前端页面】：views/admin/ChainOps.vue (/admin/blockchain)
     * 【对应前端API】：api/admin.ts -> markHistoricalMockData()
     * 【可见UI操作】：链上管理页「对账」Tab 点击【标记历史 Mock 数据】
     *
     * <p>只加标记，不改哈希与业务状态——标记是加注解，不是改事实。幂等。</p>
     */
    @AuditLog(module = "系统管理", action = "标记历史Mock数据", description = "系统管理 标记历史Mock数据")
    @PostMapping("/blockchain/mark-historical-mock")
    @Operation(summary = "标记历史Mock数据", description = "把 tx_mock_* 哈希的记录标记为历史欠账，从对账缺失告警中剥离")
    public ApiResponse<java.util.Map<String, Object>> markHistoricalMock(
            @AuthenticationPrincipal JwtUserDetails currentUser) {
        Long operatorId = currentUser == null ? null : currentUser.getUserId();
        int marked = chainReconciliationService.markHistoricalMockData(operatorId);
        java.util.Map<String, Object> result = new java.util.HashMap<>();
        result.put("marked", marked);
        return ApiResponse.success(result);
    }

    /**
     * 【业务功能】：查询死信队列（超过重试上限仍未上链的消息）
     * 【对应前端页面】：views/admin/ChainReconciliation.vue (/admin/blockchain)
     * 【对应前端API】：api/admin.ts -> getDeadLetters()
     * 【可见UI操作】：链上管理页「死信队列」Tab
     *
     * <p>此前 outbox 转 DEAD 后没有任何查询入口，消息永久滞留库里且无人可见。</p>
     */
    @AuditLog(module = "系统管理", action = "查询死信队列", description = "系统管理 查询死信队列")
    @GetMapping("/outbox/dead-letters")
    @Operation(summary = "查询死信队列", description = "分页查询发件箱消息，默认查 DEAD，传 status=ALL 查全部未删除消息")
    public ApiResponse<Page<com.oaiss.chain.entity.OutboxMessage>> listDeadLetters(
            @Parameter(description = "页码（从1开始）", example = "1") @RequestParam(defaultValue = "1") Integer page,
            @Parameter(description = "每页数量", example = "10") @RequestParam(defaultValue = "10") Integer size,
            @Parameter(description = "聚合类型筛选（REPORT / TRADE）") @RequestParam(required = false) String aggregateType,
            @Parameter(description = "状态筛选（DEAD / FAILED / PENDING / SENT / ALL）") @RequestParam(required = false) String status) {
        String normType = trimToNull(aggregateType);
        if (status == null && normType == null) {
            return ApiResponse.success(chainReconciliationService.listDeadLetters(page, size));
        }
        String effectiveStatus;
        if (status == null) {
            effectiveStatus = "DEAD";
        } else {
            String trimmed = trimToNull(status);
            effectiveStatus = trimmed == null || "ALL".equalsIgnoreCase(trimmed) ? "ALL" : trimmed;
        }
        return ApiResponse.success(
                chainReconciliationService.listDeadLetters(page, size, normType, effectiveStatus));
    }

    /**
     * 【业务功能】：重放一条死信（复位为 PENDING，交由后台调度器重新投递）
     * 【对应前端页面】：views/admin/ChainReconciliation.vue (/admin/blockchain)
     * 【对应前端API】：api/admin.ts -> replayDeadLetter()
     * 【可见UI操作】：死信列表操作列点击【重放】
     *
     * <p>只接受 DEAD 状态。重放不会改写链上任何数据——Fabric 账本不可修改，
     * 这里做的只是让「本该上链却没上」的业务重新走一遍正常投递流程。</p>
     */
    @AuditLog(module = "系统管理", action = "重放死信", description = "系统管理 重放死信")
    @PostMapping("/outbox/{id}/replay")
    @Operation(summary = "重放死信", description = "将 DEAD 状态的发件箱消息复位为 PENDING 并清零重试计数")
    public ApiResponse<com.oaiss.chain.entity.OutboxMessage> replayDeadLetter(
            @Parameter(description = "发件箱消息主键", required = true, example = "1")
            @PathVariable Long id) {
        return ApiResponse.success(chainReconciliationService.replayDeadLetter(id));
    }

    // ==================== 配额发放：行业基准值维护 ====================

    /**
     * 【业务功能】：查询行业基准值列表（配额发放依据）
     * 【对应前端页面】：views/admin/SystemConfig.vue（行业基准值区块）
     * 【可见UI操作】：选择年度查看四类机组的发电基准值
     */
    @AuditLog(module = "配额基准值", action = "LIST_BENCHMARKS", description = "查询行业基准值")
    @GetMapping("/benchmarks")
    @Operation(summary = "查询行业基准值", description = "按年度查询发电行业四类机组的基准值；不传年度返回全部")
    public ApiResponse<java.util.List<com.oaiss.chain.entity.IndustryBenchmark>> listBenchmarks(
            @Parameter(description = "基准年度，不传则返回全部", example = "2026")
            @RequestParam(required = false) Integer year) {
        return ApiResponse.success(industryBenchmarkService.list(year));
    }

    /**
     * 【业务功能】：就绪检查——某年度四类机组基准值是否齐备
     * 【可见UI操作】：审核界面提前提示「该年度基准值是否已录入」
     *
     * <p>为什么需要它：基准值缺失会让审核失败，而审核员自己无法录入（只有管理员能）。
     * 提前告知能避免他点了「通过」才收到错误、且无从修复。
     */
    @AuditLog(module = "配额基准值", action = "READINESS", description = "基准值就绪检查")
    @GetMapping("/benchmarks/readiness")
    @Operation(summary = "基准值就绪检查", description = "检查某年度四类机组基准值是否齐备")
    public ApiResponse<com.oaiss.chain.service.IndustryBenchmarkService.Readiness> benchmarkReadiness(
            @Parameter(description = "基准年度", required = true, example = "2026")
            @RequestParam Integer year) {
        return ApiResponse.success(industryBenchmarkService.readiness(year));
    }

    /**
     * 【业务功能】：新增基准值
     */
    @AuditLog(module = "配额基准值", action = "CREATE_BENCHMARK", description = "新增行业基准值")
    @PostMapping("/benchmarks")
    @Operation(summary = "新增基准值", description = "为指定行业/机组类型/年度录入发电基准值")
    public ApiResponse<com.oaiss.chain.entity.IndustryBenchmark> createBenchmark(
            @RequestBody com.oaiss.chain.entity.IndustryBenchmark input) {
        return ApiResponse.success(industryBenchmarkService.create(input));
    }

    /**
     * 【业务功能】：更新基准值
     */
    @AuditLog(module = "配额基准值", action = "UPDATE_BENCHMARK", description = "更新行业基准值")
    @PutMapping("/benchmarks/{id}")
    @Operation(summary = "更新基准值", description = "仅允许更新数值；行业/机组类型/年度/类别不可改")
    public ApiResponse<com.oaiss.chain.entity.IndustryBenchmark> updateBenchmark(
            @Parameter(description = "基准值主键", required = true, example = "1") @PathVariable Long id,
            @Parameter(description = "新基准值（正数）", required = true) @RequestParam java.math.BigDecimal value) {
        return ApiResponse.success(industryBenchmarkService.update(id, value));
    }

    /**
     * 【业务功能】：软删除基准值
     */
    @AuditLog(module = "配额基准值", action = "DELETE_BENCHMARK", description = "删除行业基准值")
    @DeleteMapping("/benchmarks/{id}")
    @Operation(summary = "删除基准值", description = "软删除；已按该值发放过配额的报告仍可回溯依据")
    public ApiResponse<Void> deleteBenchmark(
            @Parameter(description = "基准值主键", required = true, example = "1") @PathVariable Long id) {
        industryBenchmarkService.delete(id);
        return ApiResponse.success(null);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    // ==================== 配额冲正重试：已于 Phase 18 删除 ====================
    //
    // 配额冲正重试端点已于 Phase 18 删除（REQ-D4-04）。
    // 原缺陷：被删除的「配额冲正」方法在 allocateForReport 不再增加余额
    // （2026-11-03「配额只算不发」）之后仍会减 quota_account.tradable/total——
    // 没加过的配额被减掉，构成资产错账。
    // 替代路径：报告驳回时回收的是碳币，由 CarbonService.revokeQuotaQuietly →
    // CarbonCoinService.clawbackForReport（REQUIRES_NEW，失败置 REVOKE_FAILED 可重试）承担。
    // 配额层不再需要冲正：配额从不进入企业余额，无「收回」对象。
    //
    // 因此该 POST /admin/quota/{reportId}/… 冲正重试路径不再存在；不要以「返回 410」等
    // 空壳形式恢复它——那等于保留一个永远失败的入口，比删掉更难排查。
}
