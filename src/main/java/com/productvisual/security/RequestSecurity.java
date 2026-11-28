package com.productvisual.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.productvisual.account.AccountService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class RequestSecurity extends OncePerRequestFilter {
    private static final Logger LOG = LoggerFactory.getLogger(RequestSecurity.class);
    private final Map<String, Window> limits = new ConcurrentHashMap<>();
    private final AccountService accounts;
    private final ObjectMapper json;
    private record Window(long minute, int count) { }

    public RequestSecurity(AccountService accounts, ObjectMapper json) { this.accounts = accounts; this.json = json; }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() { return true; }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        long started = System.nanoTime();
        String path = req.getRequestURI();
        String requestId = UUID.randomUUID().toString();
        MDC.put("requestId", requestId);
        res.setHeader("X-Request-Id", requestId);
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("X-Frame-Options", "DENY");
        res.setHeader("Referrer-Policy", "same-origin");
        res.setHeader("Cache-Control", "no-store");
        if (path.endsWith("/events")) res.setHeader("X-Accel-Buffering", "no");
        try {
            if (!"GET".equals(req.getMethod()) && !path.equals("/api/payment/notify")) {
                String origin = req.getHeader("Origin");
                if ("cross-site".equals(req.getHeader("Sec-Fetch-Site")) || origin != null && !sameOrigin(origin, req)) {
                    reject(res, 403, "不允许跨站操作"); return;
                }
                long minute = System.currentTimeMillis() / 60000;
                String key = req.getRemoteAddr() + ":" + path;
                if (limits.size() >= 10000 && !limits.containsKey(key)) { reject(res, 429, "请求过于频繁"); return; }
                Window w = limits.compute(key, (k, old) -> new Window(minute, old != null && old.minute == minute ? old.count + 1 : 1));
                if (w.count > (path.contains("login") ? 10 : 30)) { reject(res, 429, "请求过于频繁"); return; }
            }
            boolean admin = path.startsWith("/admin/api/") && !path.equals("/admin/api/login");
            boolean user = path.startsWith("/api/") && !path.startsWith("/api/auth/wechat/")
                    && !path.equals("/api/payment/notify") && !path.startsWith("/api/download-transfer/");
            var session = req.getSession(false);
            if (admin && (session == null || session.getAttribute("admin") == null)) { reject(res, 401, "请登录管理后台"); return; }
            if (user) {
                if (session == null || session.getAttribute("uid") == null) { reject(res, 401, "请先登录"); return; }
                try { accounts.user((long) session.getAttribute("uid")); }
                catch (Exception e) { reject(res, 401, "登录已失效"); return; }
            }
            chain.doFilter(req, res);
        } finally {
            LOG.info("http request_id={} method={} status={} duration_ms={}", requestId, req.getMethod(), res.getStatus(), (System.nanoTime() - started) / 1000000);
            MDC.remove("requestId");
        }
    }

    private boolean sameOrigin(String origin, HttpServletRequest request) {
        try { URI uri = URI.create(origin); return uri.getScheme().equalsIgnoreCase(request.getScheme()) && uri.getAuthority().equalsIgnoreCase(request.getHeader("Host")); }
        catch (RuntimeException e) { return false; }
    }

    private void reject(HttpServletResponse res, int status, String message) throws IOException {
        res.setStatus(status); res.setContentType("application/json;charset=UTF-8");
        String code = switch (status) { case 401 -> "LOGIN_REQUIRED"; case 403 -> "ORIGIN_FORBIDDEN"; default -> "RATE_LIMITED"; };
        json.writeValue(res.getOutputStream(), Map.of("detail", message, "error_code", code, "request_id", MDC.get("requestId")));
    }

    @Scheduled(fixedDelay = 60000)
    void cleanup() { long minute = System.currentTimeMillis() / 60000; limits.entrySet().removeIf(e -> e.getValue().minute < minute); }
}
