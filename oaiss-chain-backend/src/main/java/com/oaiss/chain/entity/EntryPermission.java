package com.oaiss.chain.entity;

import jakarta.persistence.*;
import lombok.*;

/**
 * 入口权限表
 * 控制各角色对API入口的访问权限
 *
 * <p><b>关于 {@code is_allowed} 列（D-18-07）：</b>该列已在 Phase 17 的
 * {@code V1__init_schema.sql} 中删除，当时的依据是「全仓零读取」。实测该结论不成立——
 * {@code PermissionAspect:127} 的 {@code if (!permission.getAllowed())} 在读它。
 * 本阶段按 D-18-04「validate 必须启动」优先的原则删除该列映射，并把路径级
 * 「允许 / 拒绝」语义收敛为：<b>记录存在即允许，拒绝通过不建记录表达</b>。
 * 若将来需要重新引入「记录存在但禁止」的语义，必须同时加一次 Flyway 迁移与实体字段——
 * 只加实体字段会让 {@code ddl-auto: validate} 再次失败。
 *
 * @author OAISS Team
 */
@Entity
@Table(name = "entry_permission")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class EntryPermission extends BaseEntity {

    /**
     * 角色类型（关联用户类型）
     */
    @Column(name = "user_type", nullable = false)
    private Integer userType;

    /**
     * API路径
     */
    @Column(name = "api_path", nullable = false, length = 255)
    private String apiPath;

    /**
     * HTTP方法（GET/POST/PUT/DELETE）
     */
    @Column(name = "http_method", nullable = false, length = 10)
    private String httpMethod;
}
