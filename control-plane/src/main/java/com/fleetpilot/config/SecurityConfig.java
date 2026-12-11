package com.fleetpilot.config;

import com.fleetpilot.security.LoginAttemptService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.AnyRequestMatcher;
import org.springframework.security.web.util.matcher.MediaTypeRequestMatcher;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;

/**
 * M4 认证：控制台与 API 的最小可用防线。
 *
 * 为什么是单用户 + 环境变量：这个项目要公开演示，但不能有用户体系；
 * 一个管理员账号从 `.env` 注入、启动时 BCrypt 编码进内存，既不落库也不进仓库。
 *
 * 三条边界：
 *   1. `/api/v1/health` 放行 —— 探活不需要认证，也不含任何业务信息
 *   2. 其余全部需要认证（浏览器 session / 脚本 Basic）
 *   3. 浏览器走 CSRF 保护；带 `Authorization: Basic` 的脚本请求跳过 CSRF
 *      （浏览器不会自动附带 Basic 头，所以不存在 CSRF 攻击面）
 */
@Configuration
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "TRACE", "OPTIONS");

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public UserDetailsService userDetailsService(FleetProperties props, PasswordEncoder encoder) {
        FleetProperties.Security cfg = props.security();
        String username = cfg == null || cfg.adminUser() == null || cfg.adminUser().isBlank()
                ? "admin" : cfg.adminUser().trim();
        String raw = cfg == null ? null : cfg.adminPassword();
        if (raw == null || raw.isBlank()) {
            // 本地开发便利：没配就生成一次性随机密码并打印。
            // docker 部署必须通过 .env 注入，否则每次重启密码都会变。
            raw = randomPassword();
            log.warn("未配置 FLEET_ADMIN_PASSWORD，已生成临时密码（仅本次启动有效）：{}", raw);
        }
        return new InMemoryUserDetailsManager(
                User.withUsername(username).password(encoder.encode(raw)).roles("ADMIN").build());
    }

    /**
     * 在认证入口做失败计数。
     *
     * 不放在 Controller 里：登录是 Spring Security 的 filter 链处理的，
     * 放 Controller 根本收不到失败事件。
     */
    @Bean
    public AuthenticationProvider authenticationProvider(UserDetailsService userDetailsService,
                                                         PasswordEncoder encoder,
                                                         LoginAttemptService attempts) {
        DaoAuthenticationProvider delegate = new DaoAuthenticationProvider() {
            @Override
            public Authentication authenticate(Authentication authentication) throws AuthenticationException {
                String ip = clientIp();
                if (attempts.isBlocked(ip)) {
                    throw new LockedException("登录尝试过多，请 5 分钟后再试");
                }
                try {
                    Authentication result = super.authenticate(authentication);
                    attempts.loginSucceeded(ip);
                    return result;
                } catch (AuthenticationException e) {
                    attempts.loginFailed(ip);
                    throw e;
                }
            }
        };
        delegate.setUserDetailsService(userDetailsService);
        delegate.setPasswordEncoder(encoder);
        return delegate;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http,
                                           UserDetailsService userDetailsService,
                                           FleetProperties props) throws Exception {
        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/v1/health", "/api/v1/csrf",
                                "/login.html", "/favicon.ico", "/css/**")
                        .permitAll()
                        .anyRequest().authenticated())
                .formLogin(form -> form
                        .loginPage("/login.html")
                        .loginProcessingUrl("/login")
                        .defaultSuccessUrl("/", true)
                        .failureUrl("/login.html?error")
                        .permitAll())
                .logout(logout -> logout
                        .logoutUrl("/logout")
                        .logoutSuccessUrl("/login.html?logout")
                        .permitAll())
                // Basic 认证失败必须回 401：不指定时它会复用 formLogin 的入口点，
                // 脚本收到 302 + 登录页 HTML，误以为是接口不存在。
                .httpBasic(basic -> basic
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                // 记住我：勾选后 7 天免登录。签名密钥必须固定，
                // 否则每次重启上一次发的 cookie 都会失效，用户又得重登。
                .rememberMe(remember -> remember
                        .key(rememberKey(props))
                        .tokenValiditySeconds(7 * 24 * 3600)
                        .userDetailsService(userDetailsService))
                // 按 Accept 分流：浏览器跳登录页，脚本拿 401
                // （同时启用 formLogin 与 httpBasic 时，默认入口会统一返回 401，浏览器就打不开控制台）
                .exceptionHandling(ex -> ex
                        // /api/** 一律 401：脚本默认 Accept: */*，若走页面分支会拿到 302 + HTML，
                        // 调用方无法区分「未登录」和「接口不存在」。
                        .defaultAuthenticationEntryPointFor(
                                new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                                new AntPathRequestMatcher("/api/**"))
                        .defaultAuthenticationEntryPointFor(
                                new LoginUrlAuthenticationEntryPoint("/login.html"),
                                new MediaTypeRequestMatcher(MediaType.TEXT_HTML))
                        .defaultAuthenticationEntryPointFor(
                                new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                                AnyRequestMatcher.INSTANCE))
                .csrf(csrf -> csrf
                        .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                        // /login 豁免 CSRF：登录页要在拿到 token 之前就能提交，
                        // 否则会出现「输入被清空、无任何报错」——实际是 token 竞态导致校验失败。
                        // 登录接口本身有密码保护，伪造登录对单账号系统危害极低。
                        .ignoringRequestMatchers("/login")
                        .requireCsrfProtectionMatcher(request ->
                                !SAFE_METHODS.contains(request.getMethod()) && !isBasicAuth(request)));
        return http.build();
    }

    private static boolean isBasicAuth(HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        return auth != null && auth.startsWith("Basic ");
    }

    /** 取客户端 IP：代理场景优先 X-Forwarded-For，否则 remoteAddr。 */
    private static String clientIp() {
        var attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes sra) {
            HttpServletRequest request = sra.getRequest();
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                return forwarded.split(",")[0].trim();
            }
            return request.getRemoteAddr();
        }
        return "unknown";
    }

    /**
     * 「记住我」的签名密钥。默认值只为本地/演示可用，
     * 生产应通过 `FLEET_REMEMBER_KEY` 注入一个随机长串。
     */
    private static String rememberKey(FleetProperties props) {
        FleetProperties.Security cfg = props.security();
        String configured = cfg == null ? null : cfg.rememberKey();
        return configured == null || configured.isBlank()
                ? "fleetpilot-demo-remember-key-please-change"
                : configured;
    }

    private static String randomPassword() {
        byte[] bytes = new byte[12];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
