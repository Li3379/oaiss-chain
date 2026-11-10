package com.oaiss.chain.excel;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.service.MinioService;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;

/**
 * 模板文件安检闸门 —— 在字节进入 POI 之前完成全部文件级校验。
 *
 * <p><b>顺序（与 {@code MinioService.validateFile} 一致，并在其后追加两层）：</b>
 * 空 → 大小 → 文件名 → 扩展名 → 危险子串 → MIME → magic bytes → zip-bomb 参数。
 * 任一步失败立即抛 {@link BusinessException}，使用 {@link ErrorCode} 的原生码
 * （1001 / 1008 / 1011），不包装成 {@code CarbonException} —— 否则前端只能看到
 * 笼统的系统异常，拿不到「改文件名」或「另存为 .xlsx」这类可操作提示。</p>
 *
 * <p><b>职责边界：</b>本类<b>不检查行数</b>。行数需要解析 sheet，属于内容校验，
 * 由 {@link TemplateParser} 在检出第 2 个非空数据行时抛
 * {@code CarbonException.dataFormatError}（一份模板只承载一份报告）。
 * 两处分工是刻意的：文件安检只回答「这个字节串能不能交给 POI」，
 * 内容校验回答「这份内容能不能入库」。此条写在此处，避免后来者误以为漏了一闸。</p>
 *
 * <p><b>为什么不复用 MinioService：</b>5MB 上限是本模块独立的业务常量，
 * 不引用 {@code MinioConfig}（附件上限会随部署变化，模板上限不应跟着漂移）；
 * 危险子串黑名单直接复用其 public 常量，避免两套名单漂移。</p>
 *
 * @author OAISS Team
 */
public final class ImportFileGuard {

    /** 模板文件大小上限：5MB（独立常量，不引用 MinioConfig）。 */
    public static final long MAX_TEMPLATE_BYTES = 5L * 1024 * 1024;

    /** xlsx 只接受标准 MIME 与浏览器兜底的 octet-stream。 */
    private static final Set<String> ALLOWED_MIME_TYPES = Set.of(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/octet-stream");

    /** xlsx 是 zip 容器：首四字节必须是 PK\x03\x04。 */
    private static final byte[] XLSX_MAGIC = {0x50, 0x4B, 0x03, 0x04};

    /** zip-bomb 单条目上限（显式重设，不依赖 POI 默认值）。 */
    private static final long MAX_ENTRY_BYTES = 50L * 1024 * 1024;

    private ImportFileGuard() {
        // 纯静态工具，禁止实例化
    }

    /**
     * 读取并安检上传的模板文件。
     *
     * @param file Spring 接收到的 multipart 文件
     * @return 校验通过的完整字节（供解析器直接使用）
     * @throws BusinessException 空/文件名非法（1001）、超过 5MB（1008）、
     *                           扩展名/MIME/magic bytes 不符（1011）
     */
    public static byte[] readAndValidate(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "模板文件不能为空");
        }

        if (file.getSize() > MAX_TEMPLATE_BYTES) {
            throw new BusinessException(ErrorCode.FILE_SIZE_EXCEEDED,
                    "模板文件不能超过 5MB");
        }

        String originalFilename = file.getOriginalFilename();
        if (originalFilename == null || originalFilename.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "文件名不能为空");
        }
        if (originalFilename.contains("\0")) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "文件名包含非法空字符");
        }

        validateExtension(originalFilename);
        validateDangerousSubstrings(originalFilename);
        validateMimeType(file.getContentType());

        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new BusinessException(ErrorCode.FILE_UPLOAD_ERROR,
                    "读取上传文件失败，请重试", e);
        }

        validateMagicBytes(bytes);
        hardenZipLimits();
        return bytes;
    }

    private static void validateExtension(String filename) {
        int dotIdx = filename.lastIndexOf('.');
        String extension = (dotIdx > 0 && dotIdx < filename.length() - 1)
                ? filename.substring(dotIdx + 1).toLowerCase(Locale.ROOT)
                : "";
        if (!"xlsx".equals(extension)) {
            // .xls 是 BIFF8，需要第二套 API，本系统只支持 OOXML。
            throw new BusinessException(ErrorCode.FILE_TYPE_NOT_SUPPORTED,
                    "仅支持 .xlsx 模板；.xls 等其他格式请另存为 .xlsx 后重新上传");
        }
    }

    private static void validateDangerousSubstrings(String filename) {
        int dotIdx = filename.lastIndexOf('.');
        String baseName = (dotIdx > 0 ? filename.substring(0, dotIdx) : filename)
                .toLowerCase(Locale.ROOT);
        for (String dangerous : MinioService.DANGEROUS_SUBSTRINGS) {
            if (baseName.contains(dangerous)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "文件名包含非法扩展名或脚本特征: " + dangerous);
            }
        }
    }

    private static void validateMimeType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            // 空白 MIME 视为未知，交给 magic bytes 判定（部分客户端不传类型）
            return;
        }
        String primaryType = contentType.toLowerCase(Locale.ROOT).trim();
        int semi = primaryType.indexOf(';');
        if (semi != -1) {
            primaryType = primaryType.substring(0, semi).trim();
        }
        if (!ALLOWED_MIME_TYPES.contains(primaryType)) {
            throw new BusinessException(ErrorCode.FILE_TYPE_NOT_SUPPORTED,
                    "不支持的模板文件类型: " + contentType + "，仅支持 .xlsx");
        }
    }

    private static void validateMagicBytes(byte[] bytes) {
        if (bytes.length < XLSX_MAGIC.length) {
            throw new BusinessException(ErrorCode.FILE_TYPE_NOT_SUPPORTED,
                    "文件内容不是有效的 xlsx（内容过短）");
        }
        for (int i = 0; i < XLSX_MAGIC.length; i++) {
            if (bytes[i] != XLSX_MAGIC[i]) {
                throw new BusinessException(ErrorCode.FILE_TYPE_NOT_SUPPORTED,
                        "文件内容不是有效的 xlsx（缺少 zip 头 PK\\x03\\x04）");
            }
        }
    }

    /**
     * 显式重设 POI 的 zip-bomb 护栏。
     *
     * <p>这两个值是 JVM 全局静态设置：其他模块可能改过，因此每次安检都重设，
     * 不依赖默认值。</p>
     *
     * <p><b>为什么是 0.1 而不是 POI 默认的 0.01（WR-02）：</b>该比值是
     * 「解压后 ÷ 压缩前」的放大倍数倒数，0.01 意味着允许 <b>100:1</b> 的放大 ——
     * 5MB 上传可膨胀到约 500MB，且 POI 是整本工作簿物化之后才轮到行数护栏，
     * 等于给单请求一个廉价的内存放大器。0.1（10:1）对真实 xlsx 依然极宽松：
     * 共享字符串表通常 3:1~8:1，模板这种小文件更接近 2:1~5:1。
     * 抬高这一档只影响刻意构造的炸弹，不影响任何正常模板。</p>
     */
    private static void hardenZipLimits() {
        ZipSecureFile.setMinInflateRatio(0.1);
        ZipSecureFile.setMaxEntrySize(MAX_ENTRY_BYTES);
    }
}