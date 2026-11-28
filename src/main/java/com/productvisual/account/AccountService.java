package com.productvisual.account;

import com.productvisual.common.BusinessException;
import com.productvisual.config.AppProperties;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.List;
import java.util.Map;

@Service
public class AccountService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AppProperties config;

    public AccountService(JdbcTemplate db, TransactionTemplate tx, AppProperties config) {
        this.db = db; this.tx = tx; this.config = config;
    }

    public long login(String openid) {
        try { db.update("INSERT INTO pv_user(openid) VALUES(?)", openid); }
        catch (DuplicateKeyException ignored) { /* The unique OpenID is the registration boundary. */ }
        Map<String, Object> user = db.queryForMap("SELECT * FROM pv_user WHERE openid=?", openid);
        if (!"active".equals(user.get("status"))) throw new BusinessException(403, "USER_DISABLED", "账户已停用");
        db.update("UPDATE pv_user SET last_login_at=CURRENT_TIMESTAMP WHERE id=?", user.get("id"));
        return ((Number) user.get("id")).longValue();
    }

    public Map<String, Object> user(long id) {
        List<Map<String, Object>> rows = db.queryForList("SELECT * FROM pv_user WHERE id=?", id);
        if (rows.isEmpty() || !"active".equals(rows.getFirst().get("status")))
            throw new BusinessException(401, "LOGIN_REQUIRED", "请先登录");
        return rows.getFirst();
    }

    /** Caller holds the user lock before locking a job or a credit lot. */
    public Map<String, Object> lock(long id) {
        return db.queryForMap("SELECT * FROM pv_user WHERE id=? FOR UPDATE", id);
    }

    public void reserve(long id) {
        if (!config.paymentRequired()) return;
        if (db.update("UPDATE pv_user SET reserved=reserved+1 WHERE id=? AND credits>reserved", id) != 1)
            throw new BusinessException(402, "INSUFFICIENT_CREDITS", "可用次数不足，请先充值");
    }

    public void release(long id, String jobId) {
        if (db.update("UPDATE pv_job SET charge_status='released' WHERE id=? AND charge_status='reserved'", jobId) == 1
                && config.paymentRequired()) {
            db.update("UPDATE pv_user SET reserved=reserved-1 WHERE id=? AND reserved>0", id);
        }
    }

    public void complete(long id, String jobId, String worker) {
        tx.executeWithoutResult(s -> {
            lock(id);
            Map<String, Object> job = db.queryForMap("SELECT * FROM pv_job WHERE id=? FOR UPDATE", jobId);
            if (!"running".equals(job.get("status")) || !worker.equals(job.get("worker_id")))
                throw new BusinessException(409, "LEASE_LOST", "任务执行权已失效");
            long debit = ((Number) job.get("amount_cent")).longValue();
            String lotId = (String) job.get("lot_id");
            if (config.paymentRequired() && "reserved".equals(job.get("charge_status"))) {
                Map<String, Object> lot = db.queryForMap("SELECT * FROM pv_credit_lot WHERE user_id=? AND remaining_uses>0 ORDER BY created_at,order_id LIMIT 1 FOR UPDATE", id);
                debit = ((Number) lot.get("remaining_cent")).longValue() / ((Number) lot.get("remaining_uses")).intValue();
                lotId = lot.get("order_id").toString();
                db.update("UPDATE pv_credit_lot SET remaining_uses=remaining_uses-1, remaining_cent=remaining_cent-? WHERE order_id=?", debit, lotId);
                if (db.update("UPDATE pv_user SET credits=credits-1,reserved=reserved-1,balance_cent=balance_cent-? WHERE id=? AND reserved>0 AND credits>0 AND balance_cent>=?", debit, id, debit) != 1)
                    throw new IllegalStateException("Credit invariant violated");
            }
            db.update("UPDATE pv_job SET status='completed',progress=100,stage='生成完成',error=NULL,charge_status='completed',amount_cent=?,lot_id=?,updated_at=CURRENT_TIMESTAMP WHERE id=?", debit, lotId, jobId);
        });
    }

    public Map<String, Object> summary(long id) {
        Map<String, Object> u = user(id);
        int available = ((Number) u.get("credits")).intValue() - ((Number) u.get("reserved")).intValue();
        String openid = u.get("openid").toString();
        return Map.of("user_id", id, "openid_masked", "***" + openid.substring(Math.max(0, openid.length() - 4)),
                "balance_cent", u.get("balance_cent"), "remaining_uses", available,
                "reserved_uses", u.get("reserved"), "pay_status", available > 0 ? 1 : 0,
                "service_status", available > 0 ? "available" : "unpaid", "payment_required", config.paymentRequired());
    }
}
