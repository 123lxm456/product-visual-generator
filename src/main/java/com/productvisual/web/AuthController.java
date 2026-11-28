package com.productvisual.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.productvisual.account.AccountService;
import com.productvisual.common.BusinessException;
import com.productvisual.config.AppProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Controller;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

@Controller
@Validated
public class AuthController {
    private final AccountService accounts;
    private final AppProperties config;
    private final ObjectMapper json;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(12);
    private final String adminHash;
    public AuthController(AccountService accounts, AppProperties config, ObjectMapper json) {
        this.accounts = accounts; this.config = config; this.json = json;
        this.adminHash = config.adminPasswordHash().isBlank() ? encoder.encode("dev-admin-change-me") : config.adminPasswordHash();
    }
    public static long uid(HttpSession session) {
        Object value = session.getAttribute("uid");
        if (value == null) throw new BusinessException(401, "LOGIN_REQUIRED", "请先登录");
        return (long) value;
    }
    @GetMapping("/")
    String home(HttpServletRequest request) { return signedIn(request, "uid") ? "redirect:/app" : "forward:/login.html"; }
    @GetMapping({"/app", "/profile", "/pay"})
    String userPage(HttpServletRequest request) {
        if (!signedIn(request, "uid")) return "redirect:/?next=" + request.getRequestURI();
        return "forward:/" + (request.getRequestURI().equals("/app") ? "index" : request.getRequestURI().substring(1)) + ".html";
    }
    @GetMapping({"/admin", "/admin/users", "/admin/jobs", "/admin/payments"})
    String adminPage(HttpServletRequest request) { return signedIn(request, "admin") ? "forward:/admin.html" : "redirect:/admin/login"; }
    @GetMapping("/admin/login")
    String adminLoginPage() { return "forward:/admin-login.html"; }
    private boolean signedIn(HttpServletRequest request, String key) { return request.getSession(false) != null && request.getSession(false).getAttribute(key) != null; }

    @PostMapping("/api/auth/wechat/dev-login")
    @ResponseBody
    Map<String, Object> devLogin(@RequestParam @NotBlank @Size(max=128) String openid, HttpServletRequest request) {
        if (!config.development()) throw new BusinessException(404, "NOT_FOUND", "接口不存在");
        login(request, accounts.login(openid)); return Map.of("ok", true);
    }
    @GetMapping("/api/auth/wechat/options") @ResponseBody
    Map<String, Boolean> options() { return Map.of("development", config.development()); }
    @GetMapping("/api/auth/wechat/start")
    ResponseEntity<Void> start(@RequestParam(defaultValue="/app") String next, HttpSession session) {
        if (config.wechatAppId().isBlank()) throw new BusinessException(503, "WECHAT_UNCONFIGURED", "微信登录尚未配置，本地环境请使用开发登录");
        String state = UUID.randomUUID().toString();
        session.setAttribute("oauth_state", state); session.setAttribute("oauth_expiry", System.currentTimeMillis() + 300000);
        session.setAttribute("oauth_next", List.of("/app", "/profile", "/pay").contains(next) ? next : "/app");
        String callback = URLEncoder.encode(config.publicUrl() + "/api/auth/wechat/callback", StandardCharsets.UTF_8);
        return ResponseEntity.status(302).location(URI.create("https://open.weixin.qq.com/connect/oauth2/authorize?appid=" + config.wechatAppId()
                + "&redirect_uri=" + callback + "&response_type=code&scope=snsapi_base&state=" + state + "#wechat_redirect")).build();
    }
    @GetMapping("/api/auth/wechat/callback")
    ResponseEntity<Void> callback(@RequestParam String code, @RequestParam String state, HttpServletRequest request) throws Exception {
        HttpSession session = request.getSession(false);
        if (session == null || !state.equals(session.getAttribute("oauth_state")) || !(session.getAttribute("oauth_expiry") instanceof Long expiry) || expiry < System.currentTimeMillis())
            throw new BusinessException(400, "OAUTH_STATE", "微信授权已失效");
        String next = Objects.toString(session.getAttribute("oauth_next"), "/app");
        session.removeAttribute("oauth_state"); session.removeAttribute("oauth_expiry"); session.removeAttribute("oauth_next");
        String url = "https://api.weixin.qq.com/sns/oauth2/access_token?appid=" + config.wechatAppId() + "&secret=" + URLEncoder.encode(config.wechatSecret(), StandardCharsets.UTF_8)
                + "&code=" + URLEncoder.encode(code, StandardCharsets.UTF_8) + "&grant_type=authorization_code";
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        var response = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        JsonNode data = json.readTree(response.body());
        String openid = data.path("openid").asText();
        if (response.statusCode() != 200 || openid.isBlank() || openid.length() > 128) throw new BusinessException(502, "WECHAT_LOGIN_FAILED", "微信登录失败，请重新授权");
        login(request, accounts.login(openid)); return ResponseEntity.status(302).location(URI.create(next)).build();
    }
    private void login(HttpServletRequest request, long id) {
        request.getSession(); request.changeSessionId(); request.getSession().setAttribute("uid", id);
    }
    @PostMapping("/api/auth/logout") @ResponseBody
    Map<String, Boolean> logout(HttpSession session) { session.invalidate(); return Map.of("ok", true); }
    @GetMapping("/api/auth/me") @ResponseBody
    Map<String, Object> me(HttpSession session) { return accounts.summary(uid(session)); }
    @PostMapping("/admin/api/login") @ResponseBody
    Map<String, Boolean> adminLogin(@RequestParam @Size(max=80) String username, @RequestParam @Size(max=200) String password, HttpServletRequest request) {
        boolean passwordValid = encoder.matches(password, adminHash);
        if (!config.adminUsername().equals(username) || !passwordValid) throw new BusinessException(401, "ADMIN_LOGIN_FAILED", "用户名或密码错误");
        request.getSession(); request.changeSessionId(); request.getSession().setAttribute("admin", config.adminUsername()); return Map.of("ok", true);
    }
    @PostMapping("/admin/api/logout") @ResponseBody
    Map<String, Boolean> adminLogout(HttpSession session) { session.removeAttribute("admin"); return Map.of("ok", true); }
    @GetMapping("/admin/api/session") @ResponseBody
    Map<String, Object> adminSession(HttpSession session) { return Map.of("username", session.getAttribute("admin")); }
}
