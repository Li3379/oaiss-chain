package com.oaiss.chain.controller;

import com.oaiss.chain.exception.CarbonException;
import com.oaiss.chain.security.JwtTokenProvider;
import com.oaiss.chain.service.CarbonService;
import com.oaiss.chain.service.CarbonTemplateService;
import com.oaiss.chain.service.PowerGenerationFormulaService;
import com.oaiss.chain.service.PowerGridFormulaService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
}