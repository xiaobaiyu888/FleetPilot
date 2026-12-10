package com.fleetpilot.api;

import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 给静态登录页发放 CSRF token。
 *
 * 为什么需要这个端点：`CookieCsrfTokenRepository` 采用**延迟写 cookie**——
 * 只有 token 被真正读取时才 `saveToken`。纯静态的 login.html 没有任何模板表达式去读它，
 * 于是首次打开登录页拿不到 cookie，提交表单时 `_csrf` 为空，登录必然 403/跳回登录页。
 *
 * 访问一次这个端点，参数注入会触发 token 读取 → cookie 落地 → 登录页就能取到。
 */
@RestController
@RequestMapping("/api/v1")
public class CsrfController {

    @GetMapping("/csrf")
    public Map<String, String> csrf(CsrfToken token) {
        return Map.of("token", token.getToken(), "headerName", token.getHeaderName());
    }
}
