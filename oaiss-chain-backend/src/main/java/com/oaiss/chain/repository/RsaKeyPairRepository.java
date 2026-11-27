package com.oaiss.chain.repository;

import com.oaiss.chain.entity.RsaKeyPair;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * RSA密钥对数据访问层
 * RSA Key Pair Repository
 * 
 * @author OAISS Team
 */
@Repository
public interface RsaKeyPairRepository extends JpaRepository<RsaKeyPair, Long> {

    /**
     * 根据用户ID查找有效的密钥对
     * Find active key pair by user ID
     * 
     * @param userId 用户ID
     * @return 密钥对（如果存在）
     */
    Optional<RsaKeyPair> findByUserIdAndDeletedFalse(Long userId);

    /**
     * 根据用户ID和密钥状态查找密钥对
     * Find key pair by user ID and key status
     * 
     * @param userId 用户ID
     * @param keyStatus 密钥状态
     * @return 密钥对（如果存在）
     */
    Optional<RsaKeyPair> findByUserIdAndKeyStatusAndDeletedFalse(Long userId, Integer keyStatus);

    /**
     * 根据用户ID查找最新版本的密钥对
     * Find latest version key pair by user ID
     * 
     * @param userId 用户ID
     * @return 密钥对（如果存在）
     */
    @Query("SELECT r FROM RsaKeyPair r WHERE r.userId = :userId AND r.deleted = false " +
           "ORDER BY r.keyVersion DESC LIMIT 1")
    Optional<RsaKeyPair> findLatestByUserId(@Param("userId") Long userId);

    /**
     * 按版本升序取出该用户<b>全部未软删</b>的公钥——验签信任链的遍历入口。
     *
     * <p><b>为什么不是「最新一把」：</b>每次 {@code generateKeyPair} 都会先把旧钥
     * {@code key_status=0}（revoked），但历史签名依然是由旧钥产生的。只查最新钥
     * 会把「用已轮换钥签过的报告」判成篡改；用历史公钥验过则是密码学证明，
     * 不是放宽判据（篡改在任何一把钥下都不过）。</p>
     *
     * <p><b>为什么方法名带 {@code DeletedFalse}：</b>Spring Data 的派生查询按名字生成
     * 条件，少写这一段就会把软删钥也读回来——而快路径 {@code findById} 会显式判
     * {@code deleted=false}。两条路径口径不一致，会让回填脚本的
     * {@code --verify-mode=both} 自证检查在软删钥上自相矛盾。</p>
     *
     * <p><b>为什么升序：</b>命中判定与顺序无关（RSA 要么过要么不过），升序只是让
     * 回填与诊断日志里「v1 → v14」的读数稳定可读。</p>
     *
     * @param userId 用户ID
     * @return 该用户未软删的密钥对，按 keyVersion 升序；无钥时为空列表
     */
    List<RsaKeyPair> findAllByUserIdAndDeletedFalseOrderByKeyVersionAsc(Long userId);

    /**
     * 检查用户是否已有有效密钥对
     * Check if user has active key pair
     * 
     * @param userId 用户ID
     * @return 是否存在
     */
    boolean existsByUserIdAndDeletedFalse(Long userId);

    /**
     * 根据用户ID和密钥版本查找密钥对
     * Find key pair by user ID and key version
     * 
     * @param userId 用户ID
     * @param keyVersion 密钥版本
     * @return 密钥对（如果存在）
     */
    Optional<RsaKeyPair> findByUserIdAndKeyVersionAndDeletedFalse(Long userId, Integer keyVersion);

    /**
     * 查找所有未加密的密钥对
     * Find all key pairs where the private key is not yet encrypted
     *
     * @return 未加密的密钥对列表
     */
    List<RsaKeyPair> findByEncryptedAndDeletedFalse(Boolean encrypted);
}
