package com.oaiss.chain.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 签名结果DTO
 * Signature Result DTO
 * 
 * @author OAISS Team
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SignatureResult {

    /**
     * 签名数据（Base64编码）
     */
    private String signature;

    /**
     * 签名算法
     * 如：SHA256withRSA
     */
    private String algorithm;

    /**
     * 签名时间戳
     */
    private LocalDateTime timestamp;

    /**
     * 签名是否有效
     * 用于验签结果返回
     */
    @Builder.Default
    private Boolean valid = false;

    /**
     * 签名者用户ID
     */
    private Long signerId;

    /**
     * 本次签名实际使用的密钥行 ID（{@code rsa_key_pair.id}，AC-1）。
     *
     * <p><b>为什么必须由签名结果回传：</b>{@code signature_key_id} 若只靠一次性回填，
     * 所有新报告会永久是 NULL——「快路径」就永远不会命中，而编辑重签后的旧值会变成
     * 永久错误的归属。签名时顺手把「用了哪把钥」带回来，是让这一列有前向生命周期的
     * 唯一办法。</p>
     *
     * <p>验签响应里该字段为 null（验签命中哪把钥由 {@code SignatureVerification} 回答）。</p>
     */
    private Long keyId;
}
