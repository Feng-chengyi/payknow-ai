package com.payknow.server.config;

import com.payknow.server.security.JwtAuthenticationFilter;
import com.payknow.server.security.RestAccessDeniedHandler;
import com.payknow.server.security.RestAuthenticationEntryPoint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;

/**
 * P2 服务端安全链：无状态 JWT + 方法级 @PreAuthorize 权限矩阵。
 *
 * <p>匿名仅放行 /api/health、/api/auth/login 与 /h2-console/**；
 * H2 控制台因使用 iframe 需 frameOptions(SAMEORIGIN) 且豁免 CSRF，保持 P0 的 HTTP 200。
 *
 * <p>P4 集成修复：显式启用 .cors(Customizer.withDefaults())，使 CorsFilter 位于 Security 链前端，
 * 浏览器跨源 OPTIONS 预检在 JwtAuthenticationFilter 之前被正确处理；该配置只处理预检与响应头，
 * 不放宽任何 Bearer Token 鉴权与 @PreAuthorize / 行级权限。
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   JwtAuthenticationFilter jwtAuthenticationFilter,
                                                   RestAuthenticationEntryPoint entryPoint,
                                                   RestAccessDeniedHandler accessDeniedHandler) throws Exception {
        http
                // 预检 OPTIONS 必须在鉴权过滤器之前由 CorsFilter 处理，否则跨源请求会被 40102 短路
                .cors(Customizer.withDefaults())
                // 无状态 Bearer JWT 不依赖 Cookie，全局关闭 CSRF；H2 控制台通过 frameOptions(SAMEORIGIN) 放行 iframe
                .csrf(csrf -> csrf.disable())
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .headers(headers -> headers.frameOptions(HeadersConfigurer.FrameOptionsConfig::sameOrigin))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/health", "/api/auth/login", "/h2-console/**", "/favicon.ico")
                        .permitAll()
                        .requestMatchers("/api/config/model").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
