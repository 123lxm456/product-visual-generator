package com.productvisual.payment;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.productvisual.account.AccountService;
import com.productvisual.common.BusinessException;
import com.productvisual.config.AppProperties;
import com.productvisual.job.JobService;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@Service
public class PaymentService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AccountService accounts;
    private final WechatPayClient client;
    private final ObjectMapper json;
    private final AppProperties config;
    private final List<Map<String, Object>> packages;

    public PaymentService(JdbcTemplate db, TransactionTemplate tx, AccountService accounts, WechatPayClient client, ObjectMapper json, AppProperties config) throws IOException {
        this.db = db; this.tx = tx; this.accounts = accounts; this.client = client; this.json = json; this.config = config;
        try (var in = new ClassPathResource("catalog/payment-packages.json").getInputStream()) { packages = json.readValue(in, new TypeReference<>() { }); }
        for (var p : packages) {
            if (new BigDecimal(p.get("display_price").toString()).movePointRight(2).longValueExact() != ((Number) p.get("amount_cent")).longValue()
                    || ((Number) p.get("uses")).intValue() <= 0) throw new IllegalStateException("Invalid payment package");
        }
    }
    public List<Map<String, Object>> packages() { return packages; }

    public Map<String, Object> create(long user, String packageId, String mode, String requestId) throws Exception {
        JobService.checkRequestId(requestId);
        if (!List.of("jsapi", "native").contains(mode)) throw new BusinessException(400, "INVALID_PAYMENT_MODE", "不支持的支付方式");
        var pack = packages.stream().filter(p -> p.get("id").equals(packageId)).findFirst()
                .orElseThrow(() -> new BusinessException(400, "INVALID_PACKAGE", "套餐不存在"));
        Map<String, Object> order = tx.execute(s -> {
            accounts.lock(user);
            var existing = db.queryForList("SELECT * FROM pv_order WHERE user_id=? AND request_id=?", user, requestId);
            if (!existing.isEmpty()) {
                var previous = existing.getFirst();
                if (!packageId.equals(previous.get("package_id")) || !mode.equals(previous.get("payment_mode")))
                    throw new BusinessException(409, "IDEMPOTENCY_CONFLICT", "同一请求编号不可用于不同套餐或支付方式");
                return previous;
            }
            String id = "LB" + UUID.randomUUID().toString().replace("-", "");
            db.update("INSERT INTO pv_order(order_id,user_id,request_id,package_id,package_name,credits,total_fee,payment_mode) VALUES(?,?,?,?,?,?,?,?)", id, user, requestId, packageId, pack.get("name"), pack.get("uses"), pack.get("amount_cent"), mode);
            return db.queryForMap("SELECT * FROM pv_order WHERE order_id=?", id);
        });
        if (order.get("payload") != null) return json.readValue(order.get("payload").toString(), new TypeReference<>() { });
        // No DB transaction is held while waiting for WeChat. Duplicate out_trade_no remains provider-idempotent.
        Map<String, Object> payload = client.create(order, accounts.user(user).get("openid").toString());
        db.update("UPDATE pv_order SET payload=? WHERE order_id=? AND payload IS NULL", json.writeValueAsString(payload), order.get("order_id"));
        return payload;
    }

    public void settle(JsonNode payment) {
        if (!"SUCCESS".equals(payment.path("trade_state").asText()) || !config.merchantId().equals(payment.path("mchid").asText())
                || !config.wechatAppId().equals(payment.path("appid").asText()) || !"CNY".equals(payment.path("amount").path("currency").asText()))
            throw new BusinessException(400, "PAYMENT_MISMATCH", "支付通知内容不匹配");
        String id = payment.path("out_trade_no").asText(), transaction = payment.path("transaction_id").asText();
        if (transaction.isBlank() || transaction.length() > 80) throw new BusinessException(400, "PAYMENT_MISMATCH", "交易编号无效");
        var orders = db.queryForList("SELECT * FROM pv_order WHERE order_id=?", id);
        if (orders.isEmpty()) throw new BusinessException(404, "ORDER_NOT_FOUND", "支付订单不存在");
        long user = ((Number) orders.getFirst().get("user_id")).longValue();
        tx.executeWithoutResult(s -> {
            accounts.lock(user);
            var order = db.queryForMap("SELECT * FROM pv_order WHERE order_id=? FOR UPDATE", id);
            if (!payment.path("amount").path("total").canConvertToLong() || payment.path("amount").path("total").asLong() != ((Number) order.get("total_fee")).longValue()
                    || !accounts.user(user).get("openid").equals(payment.path("payer").path("openid").asText()))
                throw new BusinessException(400, "PAYMENT_MISMATCH", "支付金额或付款人不匹配");
            if ("paid".equals(order.get("status"))) {
                if (!transaction.equals(order.get("transaction_id"))) throw new BusinessException(409, "TRANSACTION_CONFLICT", "交易编号冲突");
                return;
            }
            db.update("UPDATE pv_order SET status='paid',transaction_id=?,paid_at=CURRENT_TIMESTAMP WHERE order_id=?", transaction, id);
            db.update("INSERT INTO pv_credit_lot(order_id,user_id,remaining_uses,remaining_cent) VALUES(?,?,?,?)", id, user, order.get("credits"), order.get("total_fee"));
            db.update("UPDATE pv_user SET credits=credits+?,balance_cent=balance_cent+? WHERE id=?", order.get("credits"), order.get("total_fee"), user);
        });
    }
    public Map<String, Object> status(long user, String id) {
        var rows = db.queryForList("SELECT order_id,status,total_fee,credits FROM pv_order WHERE order_id=? AND user_id=?", id, user);
        if (rows.isEmpty()) throw new BusinessException(404, "ORDER_NOT_FOUND", "订单不存在");
        var data = rows.getFirst(); data.put("paid", "paid".equals(data.get("status"))); return data;
    }

    @Scheduled(fixedDelay = 60000)
    void reconcile() {
        if (config.merchantId().isBlank()) return;
        // Bound each pass; reconciliation repairs lost callbacks without trusting browser payment results.
        for (var order : db.queryForList("SELECT order_id FROM pv_order WHERE status='pending' AND created_at>? AND created_at<? ORDER BY created_at LIMIT 20",
                Timestamp.from(Instant.now().minusSeconds(86400)), Timestamp.from(Instant.now().minusSeconds(60)))) {
            try { JsonNode payment = client.query(order.get("order_id").toString()); if ("SUCCESS".equals(payment.path("trade_state").asText())) settle(payment); }
            catch (Exception ignored) { /* Leave pending and retry next pass; never credit an unverifiable response. */ }
        }
    }
}
