package com.productvisual.web;

import com.productvisual.account.AccountService;
import com.productvisual.job.JobService;
import com.productvisual.payment.PaymentService;
import com.productvisual.payment.WechatPayClient;
import com.productvisual.config.AppProperties;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
public class AccountController {
    private final AccountService accounts;
    private final PaymentService payments;
    private final WechatPayClient client;
    private final JobService jobs;
    private final JdbcTemplate db;
    private final AppProperties config;
    public AccountController(AccountService accounts, PaymentService payments, WechatPayClient client, JobService jobs, JdbcTemplate db, AppProperties config) {
        this.accounts = accounts; this.payments = payments; this.client = client; this.jobs = jobs; this.db = db; this.config = config;
    }
    @GetMapping({"/api/session", "/api/payment/status"})
    Map<String, Object> summary(HttpSession session) {
        Map<String, Object> data = new LinkedHashMap<>(accounts.summary(AuthController.uid(session)));
        data.put("session_id", com.productvisual.workflow.ArtifactStore.hash(session.getId().getBytes(java.nio.charset.StandardCharsets.UTF_8)).substring(0,16));
        data.put("packages", payments.packages()); data.put("base_price_cent", 600);
        data.put("paid", !config.paymentRequired() || ((Number) data.get("remaining_uses")).intValue() > 0);
        data.put("create_url", "/api/payment/orders"); data.put("demo", config.mockAi());
        var authorization = paymentAuthorization(session);
        data.put("authorization", authorization.get("authorization"));
        data.put("authorization_expires_at", authorization.get("expires_at"));
        return data;
    }
    @GetMapping("/api/account")
    Map<String, Object> account(HttpSession session) {
        long user = AuthController.uid(session);
        Map<String, Object> data = new LinkedHashMap<>(summary(session));
        data.put("user", Map.of("id", user, "openid_masked", data.get("openid_masked"), "status", "active"));
        data.put("generation_records", jobs.history(user));
        data.put("consumption_records", db.queryForList("SELECT id AS job_id,amount_cent,updated_at AS completed_at FROM pv_job WHERE user_id=? AND charge_status='completed' ORDER BY updated_at DESC LIMIT 100", user));
        data.put("recharge_records", db.queryForList("SELECT order_id,package_name,total_fee,credits,paid_at AS pay_time,created_at AS create_time,status AS order_status FROM pv_order WHERE user_id=? AND status='paid' ORDER BY created_at DESC LIMIT 100", user));
        return data;
    }
    @PostMapping("/api/payment/authorization")
    Map<String, Object> paymentAuthorization(HttpSession session) {
        synchronized (session) {
            long now = System.currentTimeMillis()/1000;
            if (!(session.getAttribute("payment_expiry") instanceof Long expires) || expires <= now) {
                session.setAttribute("payment_token", UUID.randomUUID().toString());
                session.setAttribute("payment_expiry", now + 300);
            }
            return Map.of("authorization", session.getAttribute("payment_token"), "expires_at", session.getAttribute("payment_expiry"));
        }
    }
    public record OrderRequest(@NotBlank @Size(max=40) String packageId, @NotBlank @Size(max=16) String paymentMode,
            @NotBlank @Size(max=80) String authorization) { }
    @PostMapping("/api/payment/orders")
    Map<String, Object> order(@Valid @RequestBody OrderRequest body, @RequestHeader("X-Payment-Request-Id") String requestId, HttpSession session) throws Exception {
        if (!(session.getAttribute("payment_expiry") instanceof Long expiry) || expiry < System.currentTimeMillis()/1000
                || !java.security.MessageDigest.isEqual(body.authorization().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                Objects.toString(session.getAttribute("payment_token"), "").getBytes(java.nio.charset.StandardCharsets.UTF_8)))
            throw new com.productvisual.common.BusinessException(403, "PAYMENT_AUTHORIZATION", "支付授权无效或已过期，请刷新页面");
        return payments.create(AuthController.uid(session), body.packageId(), body.paymentMode(), requestId);
    }
    @GetMapping("/api/payment/orders/{id}")
    Map<String, Object> orderStatus(@PathVariable String id, HttpSession session) { return payments.status(AuthController.uid(session), id); }
    @PostMapping("/api/payment/notify")
    Map<String, String> notify(@RequestBody String body, @RequestHeader("Wechatpay-Timestamp") String timestamp,
            @RequestHeader("Wechatpay-Nonce") String nonce, @RequestHeader("Wechatpay-Serial") String serial,
            @RequestHeader("Wechatpay-Signature") String signature) throws Exception {
        client.verify(timestamp, nonce, serial, signature, body); payments.settle(client.decrypt(body)); return Map.of("code", "SUCCESS", "message", "成功");
    }
}
