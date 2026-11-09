package com.oaiss.chain.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.oaiss.chain.dto.CaptchaResponse;
import com.oaiss.chain.security.JwtTokenProvider;
import com.oaiss.chain.service.CaptchaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = CaptchaController.class)
@AutoConfigureMockMvc(addFilters = false)
class CaptchaControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private CaptchaService captchaService;

    @MockBean
    private JwtTokenProvider jwtTokenProvider;

    private CaptchaResponse captchaResponse;

    @BeforeEach
    void setUp() {
        captchaResponse = CaptchaResponse.builder()
                .captchaKey("captcha-uuid-123")
                .captchaImage("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAA...")
                .expiresIn(300L)
                .build();
    }

    @Test
    @DisplayName("生成图形验证码成功")
    void testGenerateSuccess() throws Exception {
        when(captchaService.generateCaptcha()).thenReturn(captchaResponse);

        mockMvc.perform(get("/captcha/generate"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.captchaKey").value("captcha-uuid-123"))
                .andExpect(jsonPath("$.data.captchaImage").exists());

        verify(captchaService).generateCaptcha();
    }

    @Test
    @DisplayName("验证验证码成功")
    void testVerifySuccess() throws Exception {
        Map<String, String> body = new HashMap<>();
        body.put("captchaKey", "captcha-uuid-123");
        body.put("captchaCode", "1234");

        when(captchaService.verifyCaptcha("captcha-uuid-123", "1234")).thenReturn(true);

        mockMvc.perform(post("/captcha/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(true));

        verify(captchaService).verifyCaptcha("captcha-uuid-123", "1234");
    }

    @Test
    @DisplayName("验证验证码失败")
    void testVerifyFail() throws Exception {
        Map<String, String> body = new HashMap<>();
        body.put("captchaKey", "captcha-uuid-123");
        body.put("captchaCode", "wrong");

        when(captchaService.verifyCaptcha("captcha-uuid-123", "wrong")).thenReturn(false);

        mockMvc.perform(post("/captcha/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(false));

        verify(captchaService).verifyCaptcha("captcha-uuid-123", "wrong");
    }
}
