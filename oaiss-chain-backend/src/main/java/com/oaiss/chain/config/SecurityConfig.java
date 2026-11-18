package com.oaiss.chain.config;

import com.oaiss.chain.security.JwtAccessDeniedHandler;
import com.oaiss.chain.security.JwtAuthenticationEntryPoint;
import com.oaiss.chain.security.JwtAuthenticationFilter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import org.springframework.beans.factory.annotation.Value;

import java.util.List;

/**
 * Spring Security配置
 * Security Configuration
 *
 * @author OAISS Team
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
@Slf4j
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final JwtAuthenticationEntryPoint jwtAuthenticationEntryPoint;
    private final JwtAccessDeniedHandler jwtAccessDeniedHandler;

    @Value("${app.cors.allowed-origins}")
    private List<String> allowedOrigins;

    /**
     * 允许的 Origin <b>模式</b>（支持通配），仅开发环境使用，默认空。
     *
     * <p><b>为什么需要它</b>：{@code allowed-origins} 是精确白名单，只写到 5174。
     * Vite 在 5173 被占用时自动跳到 5175、5176……于是整个 B 端登录立刻被 CORS 拒成
     * 403，而前端只看到「无权限」，完全指错方向。2026-11-18 实地遇到过。
     *
     * <p>该键只在 {@code application-local.yml} / {@code application-dev.yml} 配成
     * {@code http://localhost:*, http://127.0.0.1:*}；生产 profile 不设此键，
     * 仍然走 {@code allowed-origins} 的显式枚举。
     *
     * <p><b>必须用 pattern 而非 origin 通配</b>：一旦开启
     * {@code allowCredentials(true)}，Spring 会拒绝 {@code setAllowedOrigins("*")}，
     * 只接受 {@code setAllowedOriginPatterns}。
     */
    @Value("${app.cors.allowed-origin-patterns:}")
    private List<String> allowedOriginPatterns;

    /**
     * 安全过滤器链配置
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                // CSRF protection disabled: JWT-based stateless API is not vulnerable to CSRF attacks.
                // Tokens are stored in sessionStorage (not cookies), so browsers never auto-attach them.
                // Spring Security 6.x deferred CSRF tokens + filter ordering caused POST requests
                // to return 401 (misinterpreted as session expiry) instead of the intended 403.
                // SAFETY: If sessionCreationPolicy is ever changed from STATELESS, or cookie-based
                // auth is introduced, CSRF MUST be re-enabled. See SecurityStartupValidator for guards.
                .csrf(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // 公开端点
                        .requestMatchers(
                                "/auth/login",
                                "/auth/register",
                                "/auth/captcha",
                                "/auth/refresh",
                                "/auth/check-ip",
                                "/captcha/**",
                                "/search/market-overview"
                        ).permitAll()
                        // Swagger文档 - 需要认证（生产环境通过springdoc.enabled=false完全禁用）
                        .requestMatchers(
                                "/swagger-ui/**",
                                "/swagger-ui.html",
                                "/v1/api-docs/**",
                                "/v3/api-docs/**"
                        ).authenticated()
                        // Actuator: health与info公开（探针用途），其余运维端点（如metrics/prometheus）仅限ADMIN访问，防路由枚举与拓扑探测
                        .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                        .requestMatchers("/actuator/info").permitAll()
                        .requestMatchers("/actuator/**").hasRole("ADMIN")
                        // 其余接口：角色控制由 @PreAuthorize 注解在 Controller 方法上完成
                        .anyRequest().authenticated()
                )
                .exceptionHandling(exception -> exception
                        .authenticationEntryPoint(jwtAuthenticationEntryPoint)
                        .accessDeniedHandler(jwtAccessDeniedHandler)
                )
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                // Security headers for defense-in-depth
                .headers(headers -> headers
                        .contentSecurityPolicy(csp -> csp.policyDirectives(
                                "default-src 'self'; "
                                + "script-src 'self'; "
                                + "style-src 'self' 'unsafe-inline'; "
                                + "img-src 'self' data: blob:; "
                                + "font-src 'self'; "
                                + "connect-src 'self'; "
                                + "frame-ancestors 'none'"))
                        .referrerPolicy(ref -> ref.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                        .xssProtection(xss -> xss.headerValue(
                                org.springframework.security.web.header.writers.XXssProtectionHeaderWriter.HeaderValue.ENABLED_MODE_BLOCK))
                        .contentTypeOptions(cto -> {})
                        .frameOptions(frame -> frame.deny())
                        .httpStrictTransportSecurity(hsts -> hsts
                                .includeSubDomains(true)
                                .maxAgeInSeconds(31536000))
                );

        return http.build();
    }

    /**
     * CORS配置
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        // 模式优先：开发环境用它容纳 Vite 的端口漂移；生产不配此键，
        // 自动回落到下面的精确白名单。两者同时设置时 Spring 以 pattern 为准，
        // 因此「配了 pattern」就等于「本环境放宽为模式匹配」——这正是本键的语义。
        if (allowedOriginPatterns != null && !allowedOriginPatterns.isEmpty()) {
            configuration.setAllowedOriginPatterns(allowedOriginPatterns);
            log.info("CORS: 使用 Origin 模式白名单 {}（仅开发环境）", allowedOriginPatterns);
        } else {
            configuration.setAllowedOrigins(allowedOrigins);
        }
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("Authorization", "Content-Type", "Refresh-Token"));
        configuration.setExposedHeaders(List.of("Authorization", "Content-Type"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    /**
     * 密码编码器
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /**
     * 认证管理器
     */
    @Bean
    public AuthenticationManager authenticationManager(
            AuthenticationConfiguration authenticationConfiguration) throws Exception {
        return authenticationConfiguration.getAuthenticationManager();
    }
}
