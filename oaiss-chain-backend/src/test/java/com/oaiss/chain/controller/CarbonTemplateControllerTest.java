package com.oaiss.chain.controller;

import com.oaiss.chain.constant.ErrorCode;
import com.oaiss.chain.dto.ImportErrorItem;
import com.oaiss.chain.dto.TemplatePreviewResponse;
import com.oaiss.chain.exception.BusinessException;
import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.security.JwtTokenProvider;
import com.oaiss.chain.service.CarbonService;
import com.oaiss.chain.service.CarbonTemplateService;
import com.oaiss.chain.service.IndustryBenchmarkService;
import com.oaiss.chain.service.PowerGenerationFormulaService;
import com.oaiss.chain.service.PowerGridFormulaService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 模板端点切片测试：下载响应头与二进制契约、导入预览的信封语义。
 *
 * <p><b>为什么本类不断言 403：</b>{@code @AutoConfigureMockMvc(addFilters = false)}
 * 的切片不会创建方法级安全代理，{@code @PreAuthorize} 在此类测试里根本不会执行。
 * 「仅企业可调」由 {@link com.oaiss.chain.security.EndpointAuthorizationTest}
 * 在带 {@code @EnableMethodSecurity} 的最小上下文里真跑验证。</p>
 *
 * @author OAISS Team
 */
@WebMvcTest(controllers = CarbonController.class)
@AutoConfigureMockMvc(addFilters = false)
class CarbonTemplateControllerTest {

    private static final String XLSX_MIME =
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private CarbonService carbonService;

    @MockBean
    private PowerGridFormulaService powerGridFormulaService;

    @MockBean
    private PowerGenerationFormulaService powerGenerationFormulaService;

    @MockBean
    private CarbonTemplateService carbonTemplateService;

    /**
     * Phase 15（15-03）给 {@code CarbonController} 增加了第 5 个构造参数
     * {@code IndustryBenchmarkService}（服务企业填报侧的只读基准值查询，REQ-P-02）。
     * {@code @WebMvcTest} 只装配 Controller 切片，容器里没有该 Bean 的自动实现，
     * 缺这一个 {@code @MockBean} 会让整个 ApplicationContext 启动失败——
     * 本类 6 个用例全部报 {@code No qualifying bean}，而不是某个断言失败。
     */
    @MockBean
    private IndustryBenchmarkService industryBenchmarkService;

    @MockBean
    private JwtTokenProvider jwtTokenProvider;

    // ==================== Download Template Tests ====================

    @Test
    @DisplayName("下载发电模板-返回 xlsx 二进制与 RFC 5987 文件名")
    void downloadTemplate_powgen_returnsXlsxBinary() throws Exception {
        byte[] bytes = {0x50, 0x4B, 0x03, 0x04, 0x01, 0x02, 0x03};
        when(carbonTemplateService.generateTemplate("POWGEN_25")).thenReturn(bytes);

        mockMvc.perform(get("/carbon/templates/POWGEN_25"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.parseMediaType(XLSX_MIME)))
                .andExpect(header().string("Content-Disposition", containsString("attachment")))
                .andExpect(header().string("Content-Disposition", containsString("filename*=UTF-8''")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().bytes(bytes));

        verify(carbonTemplateService).generateTemplate("POWGEN_25");
    }

    @Test
    @DisplayName("下载电网模板-文件名与发电模板不同")
    void downloadTemplate_powerGrid_returnsDifferentFilename() throws Exception {
        byte[] bytes = {0x50, 0x4B, 0x03, 0x04, 0x04, 0x05};
        when(carbonTemplateService.generateTemplate("POWERGRID_9")).thenReturn(bytes);

        mockMvc.perform(get("/carbon/templates/POWERGRID_9"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.parseMediaType(XLSX_MIME)))
                .andExpect(header().string("Content-Disposition", containsString("attachment")))
                .andExpect(header().string("Content-Disposition", containsString("filename*=UTF-8''")))
                // 电网（URL 编码）出现在文件名中，证明实际使用的是电网模板名
                .andExpect(header().string("Content-Disposition", containsString("%E7%94%B5%E7%BD%91")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().bytes(bytes));

        verify(carbonTemplateService).generateTemplate("POWERGRID_9");
    }

    @Test
    @DisplayName("下载模板失败-不支持的模板类型返回 3003")
    void downloadTemplate_unknownType_returnsDataFormatError() throws Exception {
        when(carbonTemplateService.generateTemplate("UNKNOWN"))
                .thenThrow(CarbonException.dataFormatError("不支持模板类型: UNKNOWN"));

        mockMvc.perform(get("/carbon/templates/UNKNOWN"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(3003));
    }

    // ==================== Import Template Tests ====================

    @Test
    @DisplayName("导入模板成功-valid=true 返回可落库预览")
    void importTemplate_validPreview_returnsSuccessEnvelope() throws Exception {
        TemplatePreviewResponse preview = TemplatePreviewResponse.builder()
                .valid(true)
                .templateType("POWGEN_25")
                // 生产侧 MAX_REPORT_ROWS = 1，一份模板只承载一份报告；
                // mock 若写 2 会造出一个解析器永远无法产出的状态（IN-15）。
                .rowCount(1)
                .totalEmission(new BigDecimal("1234.5000"))
                .errors(List.of())
                .totalErrors(0)
                .truncated(false)
                .emissionData("{\"scope1\":[],\"scope2\":{\"activity_data\":0}}")
                .suggestedMeta(Map.of("accountingPeriod", "2024-Q4", "reportingYear", 2024))
                .netElectricityNegative(false)
                .build();
        when(carbonTemplateService.importAndPreview(any())).thenReturn(preview);

        mockMvc.perform(multipart("/carbon/reports/import").file(xlsxFile()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("模板解析成功"))
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.templateType").value("POWGEN_25"))
                .andExpect(jsonPath("$.data.totalEmission").value(1234.5000))
                .andExpect(jsonPath("$.data.emissionData").isNotEmpty())
                .andExpect(jsonPath("$.data.suggestedMeta").isNotEmpty());

        verify(carbonTemplateService).importAndPreview(any());
    }

    @Test
    @DisplayName("导入模板-valid=false 仍是 200，错误五要素完整")
    void importTemplate_invalidPreview_returnsHttp200WithErrors() throws Exception {
        TemplatePreviewResponse preview = TemplatePreviewResponse.builder()
                .valid(false)
                .templateType("POWGEN_25")
                .rowCount(1)
                .errors(List.of(new ImportErrorItem(5, "rawCoalFc", "C5",
                        "import.notNumber", ">= 0", List.of("abc"))))
                .totalErrors(1)
                .truncated(false)
                .build();
        when(carbonTemplateService.importAndPreview(any())).thenReturn(preview);

        mockMvc.perform(multipart("/carbon/reports/import").file(xlsxFile()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("模板存在待修正项"))
                .andExpect(jsonPath("$.data.valid").value(false))
                .andExpect(jsonPath("$.data.errors").isArray())
                .andExpect(jsonPath("$.data.errors[0].row").value(5))
                .andExpect(jsonPath("$.data.errors[0].column").value("rawCoalFc"))
                .andExpect(jsonPath("$.data.errors[0].cell").value("C5"))
                .andExpect(jsonPath("$.data.errors[0].errorCode").value("import.notNumber"))
                .andExpect(jsonPath("$.data.errors[0].expected").value(">= 0"))
                .andExpect(jsonPath("$.data.emissionData").value(nullValue()));
    }

    @Test
    @DisplayName("导入模板失败-文件类型被拒返回 1011")
    void importTemplate_fileTypeRejected_returns1011() throws Exception {
        when(carbonTemplateService.importAndPreview(any()))
                .thenThrow(new BusinessException(ErrorCode.FILE_TYPE_NOT_SUPPORTED, "仅支持 .xlsx"));

        mockMvc.perform(multipart("/carbon/reports/import").file(xlsxFile()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1011));
    }

    /**
     * IN-05：不发任何 part，模拟「用户点了导入但没选到文件」。
     *
     * <p>断言的是<b>响应体形态</b>而不是具体数字：缺 part 的原始异常是
     * {@code MissingServletRequestPartException}，没有被全局处理器接管时，
     * Spring 会走默认错误页 —— 状态码同样是 400，但响应体不是 {@code {code,message}}
     * 信封，前端拦截器取不到 {@code code}，只能弹一句通用失败。
     * 所以这里必须断言 {@code $.code} 存在且等于 PARAM_ERROR。</p>
     */
    @Test
    @DisplayName("导入模板-缺少 file 部件返回信封体而非默认错误页")
    void importTemplate_missingFilePart_returnsEnvelope() throws Exception {
        mockMvc.perform(multipart("/carbon/reports/import"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(ErrorCode.PARAM_ERROR))
                .andExpect(jsonPath("$.message").exists());
    }

    private MockMultipartFile xlsxFile() {
        return new MockMultipartFile("file", "t.xlsx", XLSX_MIME,
                new byte[]{0x50, 0x4B, 0x03, 0x04});
    }
}