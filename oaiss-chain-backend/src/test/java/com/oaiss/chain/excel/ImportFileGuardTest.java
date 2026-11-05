package com.oaiss.chain.excel;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.exception.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 文件安检六道闸：错误码决定前端文案分支，因此每个用例都断言原生码，
 * 而不是只断言「抛了异常」。
 */
class ImportFileGuardTest {

    private static final String XLSX_MIME =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    /** 最小 zip 头：magic bytes 校验只看这四字节。 */
    private static final byte[] XLSX_BYTES = {0x50, 0x4B, 0x03, 0x04, 0x14, 0x00};

    @Test
    @DisplayName(".xlsx + xlsx MIME + PK 头 → 返回字节与输入完全一致")
    void readAndValidate_validXlsx_returnsSameBytes() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "template.xlsx", XLSX_MIME, XLSX_BYTES);

        byte[] result = ImportFileGuard.readAndValidate(file);

        assertArrayEquals(XLSX_BYTES, result);
    }

    @Test
    @DisplayName("null 文件 → 1001")
    void readAndValidate_nullFile_throwsParamError() {
        BusinessException exception = assertThrows(BusinessException.class,
                () -> ImportFileGuard.readAndValidate(null));

        assertEquals(ErrorCode.PARAM_ERROR, exception.getCode().intValue());
    }

    @Test
    @DisplayName("空文件 → 1001")
    void readAndValidate_emptyFile_throwsParamError() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "template.xlsx", XLSX_MIME, new byte[0]);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> ImportFileGuard.readAndValidate(file));

        assertEquals(ErrorCode.PARAM_ERROR, exception.getCode().intValue());
    }

    @Test
    @DisplayName("6MB 字节 → 1008（大小闸在扩展名与内容之前）")
    void readAndValidate_sixMegabytes_throwsFileSizeExceeded() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "template.xlsx", XLSX_MIME, new byte[6 * 1024 * 1024]);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> ImportFileGuard.readAndValidate(file));

        assertEquals(ErrorCode.FILE_SIZE_EXCEEDED, exception.getCode().intValue());
        assertTrue(exception.getMessage().contains("5MB"),
                "消息必须写明 5MB 上限，实际: " + exception.getMessage());
    }

    @Test
    @DisplayName(".xls → 1011，且消息告诉用户另存为 .xlsx")
    void readAndValidate_xlsExtension_throwsTypeNotSupportedWithHint() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "template.xls", XLSX_MIME, XLSX_BYTES);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> ImportFileGuard.readAndValidate(file));

        assertEquals(ErrorCode.FILE_TYPE_NOT_SUPPORTED, exception.getCode().intValue());
        assertTrue(exception.getMessage().contains(".xlsx"),
                "拒绝 .xls 时必须给出 .xlsx 的改法，实际: " + exception.getMessage());
    }

    @Test
    @DisplayName(".txt → 1011")
    void readAndValidate_txtExtension_throwsTypeNotSupported() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "template.txt", "text/plain", XLSX_BYTES);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> ImportFileGuard.readAndValidate(file));

        assertEquals(ErrorCode.FILE_TYPE_NOT_SUPPORTED, exception.getCode().intValue());
    }

    @Test
    @DisplayName(".xlsx 文件名但内容是纯文本 → 1011（magic bytes 拦截伪造）")
    void readAndValidate_plainTextContent_throwsTypeNotSupported() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "template.xlsx", XLSX_MIME, "hello".getBytes());

        BusinessException exception = assertThrows(BusinessException.class,
                () -> ImportFileGuard.readAndValidate(file));

        assertEquals(ErrorCode.FILE_TYPE_NOT_SUPPORTED, exception.getCode().intValue());
    }

    @Test
    @DisplayName("evil.php.xlsx 双扩展名 → 1001（危险子串）")
    void readAndValidate_doubleExtensionWithPhp_throwsParamError() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "evil.php.xlsx", XLSX_MIME, XLSX_BYTES);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> ImportFileGuard.readAndValidate(file));

        assertEquals(ErrorCode.PARAM_ERROR, exception.getCode().intValue());
    }

    @Test
    @DisplayName("MIME 为 text/html → 1011")
    void readAndValidate_htmlMime_throwsTypeNotSupported() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "template.xlsx", "text/html", XLSX_BYTES);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> ImportFileGuard.readAndValidate(file));

        assertEquals(ErrorCode.FILE_TYPE_NOT_SUPPORTED, exception.getCode().intValue());
    }

    @Test
    @DisplayName("MIME 为 application/octet-stream → 放行到 magic bytes 判定")
    void readAndValidate_octetStreamMime_passes() {
        MockMultipartFile file = new MockMultipartFile(
                "file", "template.xlsx", "application/octet-stream", XLSX_BYTES);

        byte[] result = ImportFileGuard.readAndValidate(file);

        assertArrayEquals(XLSX_BYTES, result);
    }

    @Test
    @DisplayName("文件名为 null → 1001")
    void readAndValidate_nullFilename_throwsParamError() {
        MockMultipartFile file = new MockMultipartFile(
                "file", null, XLSX_MIME, XLSX_BYTES);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> ImportFileGuard.readAndValidate(file));

        assertEquals(ErrorCode.PARAM_ERROR, exception.getCode().intValue());
    }
}