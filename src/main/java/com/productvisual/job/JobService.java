package com.productvisual.job;

import com.productvisual.account.AccountService;
import com.productvisual.common.BusinessException;
import com.productvisual.config.AppProperties;
import com.productvisual.security.TransferTokens;
import com.productvisual.workflow.ArtifactStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Semaphore;

@Service
public class JobService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AccountService accounts;
    private final ArtifactStore files;
    private final AppProperties config;
    private final TransferTokens tokens;
    private final Semaphore uploads = new Semaphore(2, true);

    public JobService(JdbcTemplate db, TransactionTemplate tx, AccountService accounts, ArtifactStore files, AppProperties config, TransferTokens tokens) {
        this.db = db; this.tx = tx; this.accounts = accounts; this.files = files; this.config = config; this.tokens = tokens;
    }

    public Map<String, Object> create(long user, String requestId, byte[] image) throws IOException {
        return create(user, requestId, () -> image);
    }
    @FunctionalInterface
    public interface UploadSource { byte[] read() throws IOException; }
    public Map<String, Object> create(long user, String requestId, UploadSource source) throws IOException {
        return create(user, requestId, source, null, null);
    }
    public Map<String, Object> create(long user, String requestId, UploadSource source, UploadSource detail, UploadSource style) throws IOException {
        checkRequestId(requestId);
        if (!uploads.tryAcquire()) throw new BusinessException(429, "UPLOAD_BUSY", "上传处理繁忙，请稍后重试");
        Path input = null;
        try {
            byte[] sanitized = files.sanitize(source.read());
            byte[] detailBytes = detail == null ? null : files.sanitize(detail.read());
            byte[] styleBytes = style == null ? null : files.sanitize(style.read());
            String hash = requestHash(sanitized, detailBytes, styleBytes);
            var previous = db.queryForList("SELECT * FROM pv_job WHERE user_id=? AND request_id=?", user, requestId);
            if (!previous.isEmpty()) return sameRequest(previous.getFirst(), hash);
            String id = UUID.randomUUID().toString().replace("-", "");
            input = files.directory(user, id).resolve("input.png"); files.write(input, sanitized);
            if (detailBytes != null) files.write(input.resolveSibling("detail.png"), detailBytes);
            if (styleBytes != null) files.write(input.resolveSibling("style.png"), styleBytes);
            String actualId = tx.execute(s -> {
                // Cross-process admission boundary: bounded queue and account reservation commit together.
                db.queryForObject("SELECT id FROM pv_admission WHERE id=1 FOR UPDATE", Integer.class);
                accounts.lock(user);
                var existing = db.queryForList("SELECT * FROM pv_job WHERE user_id=? AND request_id=?", user, requestId);
                if (!existing.isEmpty()) { sameRequest(existing.getFirst(), hash); return existing.getFirst().get("id").toString(); }
                admit(user);
                accounts.reserve(user);
                db.update("INSERT INTO pv_job(id,user_id,request_id,input_hash) VALUES(?,?,?,?)", id, user, requestId, hash);
                return id;
            });
            if (!id.equals(actualId)) discardUpload(input.getParent());
            input = null;
            return view(require(user, actualId), false);
        } finally {
            uploads.release();
            if (input != null) discardUpload(input.getParent());
        }
    }
    public static String requestHash(byte[] input, byte[] detail, byte[] style) {
        if (detail == null && style == null) return ArtifactStore.hash(input);
        return ArtifactStore.hash((ArtifactStore.hash(input) + ":detail:" + (detail == null ? "" : ArtifactStore.hash(detail))
                + ":style:" + (style == null ? "" : ArtifactStore.hash(style))).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    private void discardUpload(Path directory) throws IOException {
        for (String filename : List.of("input.png", "detail.png", "style.png")) Files.deleteIfExists(directory.resolve(filename));
        Files.deleteIfExists(directory);
    }

    private Map<String, Object> sameRequest(Map<String, Object> row, String hash) {
        if (!hash.equals(row.get("input_hash"))) throw new BusinessException(409, "IDEMPOTENCY_CONFLICT", "同一请求编号不可用于不同图片");
        return view(row, false);
    }
    public static void checkRequestId(String requestId) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9_-]{8,80}"))
            throw new BusinessException(400, "INVALID_REQUEST_ID", "需要8至80位的 Idempotency-Key 请求头");
    }
    private void admit(long user) {
        int queued = db.queryForObject("SELECT COUNT(*) FROM pv_job WHERE status='queued'", Integer.class);
        int userActive = db.queryForObject("SELECT COUNT(*) FROM pv_job WHERE user_id=? AND status IN ('queued','running')", Integer.class, user);
        if (queued >= config.queueCapacity() || userActive >= config.perUserLimit()) throw new BusinessException(429, "QUEUE_FULL", "任务队列或个人任务数已达上限");
    }
    public Map<String, Object> require(long user, String id) {
        files.directory(user, id);
        var rows = db.queryForList("SELECT * FROM pv_job WHERE id=? AND user_id=?", id, user);
        if (rows.isEmpty()) throw new BusinessException(404, "JOB_NOT_FOUND", "任务不存在");
        return rows.getFirst();
    }
    public Map<String, Object> resume(long user, String id) {
        require(user, id);
        tx.executeWithoutResult(s -> {
            db.queryForObject("SELECT id FROM pv_admission WHERE id=1 FOR UPDATE", Integer.class);
            accounts.lock(user);
            var job = db.queryForMap("SELECT * FROM pv_job WHERE id=? FOR UPDATE", id);
            if (!"failed".equals(job.get("status"))) throw new BusinessException(409, "NOT_RECOVERABLE", "仅失败任务可以恢复");
            if (!files.valid(files.directory(user, id).resolve("input.png"))) throw new BusinessException(409, "INPUT_MISSING", "输入图片缺失或损坏");
            admit(user);
            if (!"completed".equals(job.get("charge_status"))) accounts.reserve(user);
            db.update("UPDATE pv_job SET status='queued',stage='等待恢复',error=NULL,charge_status=CASE WHEN charge_status='completed' THEN 'completed' ELSE 'reserved' END,resume_count=resume_count+1,worker_id=NULL,heartbeat=NULL,started_at=NULL,updated_at=CURRENT_TIMESTAMP WHERE id=?", id);
        });
        return view(require(user, id), false);
    }
    public Map<String, Object> cancel(long user, String id) {
        require(user, id);
        tx.executeWithoutResult(s -> {
            accounts.lock(user);
            if (db.update("UPDATE pv_job SET status='cancelled',stage='已取消',updated_at=CURRENT_TIMESTAMP WHERE id=? AND status='queued'", id) != 1)
                throw new BusinessException(409, "JOB_NOT_QUEUED", "仅排队任务可以取消");
            accounts.release(user, id);
        });
        return view(require(user, id), false);
    }

    public Map<String, Object> claim(String worker) {
        return tx.execute(s -> {
            db.queryForObject("SELECT id FROM pv_admission WHERE id=1 FOR UPDATE", Integer.class);
            // Prefer a user with fewer running jobs, then least recently dispatched; preserve their FIFO.
            var candidates = db.queryForList("SELECT j.id,j.user_id FROM pv_job j JOIN pv_user u ON u.id=j.user_id WHERE j.status='queued' ORDER BY (SELECT COUNT(*) FROM pv_job r WHERE r.user_id=j.user_id AND r.status='running'), COALESCE(u.last_dispatched,u.created_at),j.created_at,j.id LIMIT 1");
            if (candidates.isEmpty()) return null;
            var candidate = candidates.getFirst();
            accounts.lock(((Number) candidate.get("user_id")).longValue());
            if (db.update("UPDATE pv_job SET status='running',worker_id=?,heartbeat=CURRENT_TIMESTAMP,started_at=CURRENT_TIMESTAMP,stage='分析商品',updated_at=CURRENT_TIMESTAMP WHERE id=? AND status='queued'", worker, candidate.get("id")) != 1) return null;
            db.update("UPDATE pv_user SET last_dispatched=CURRENT_TIMESTAMP WHERE id=?", candidate.get("user_id"));
            return db.queryForMap("SELECT * FROM pv_job WHERE id=?", candidate.get("id"));
        });
    }
    public void progress(String id, String worker, int progress, String stage) {
        if (db.update("UPDATE pv_job SET progress=?,stage=?,updated_at=CURRENT_TIMESTAMP WHERE id=? AND status='running' AND worker_id=?", progress, stage, id, worker) != 1)
            throw new BusinessException(409, "LEASE_LOST", "任务执行权已失效");
    }
    public void publish(long user, String id, String lease, Path staged, String filename) {
        tx.executeWithoutResult(s -> {
            accounts.lock(user);
            var job = db.queryForMap("SELECT status,worker_id FROM pv_job WHERE id=? FOR UPDATE", id);
            if (!"running".equals(job.get("status")) || !lease.equals(job.get("worker_id")))
                throw new BusinessException(409, "LEASE_LOST", "任务执行权已失效");
            try { files.write(files.directory(user, id).resolve(filename), Files.readAllBytes(staged)); }
            catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            if (filename.matches("panel-0[1-5]\\.png")) {
                String panels = db.queryForObject("SELECT completed_panels FROM pv_job WHERE id=?", String.class, id);
                Set<String> completed = new TreeSet<>(Arrays.asList(panels.split(","))); completed.remove("");
                completed.add(Integer.toString(Integer.parseInt(filename.substring(6,8))));
                db.update("UPDATE pv_job SET completed_panels=?,progress=?,stage=?,updated_at=CURRENT_TIMESTAMP WHERE id=?", String.join(",",completed),20+completed.size()*10,"已生成"+completed.size()+"/5张展示图",id);
            }
        });
    }
    public void checkpoints(String id, String lease, Set<Integer> complete) {
        db.update("UPDATE pv_job SET completed_panels=?,updated_at=CURRENT_TIMESTAMP WHERE id=? AND worker_id=? AND status='running'",
                complete.stream().sorted().map(String::valueOf).collect(java.util.stream.Collectors.joining(",")), id, lease);
    }
    public void fail(long user, String id, String worker, String error) {
        tx.executeWithoutResult(s -> {
            accounts.lock(user);
            if (db.update("UPDATE pv_job SET status='failed',stage='任务失败，可恢复',error=?,updated_at=CURRENT_TIMESTAMP WHERE id=? AND status IN ('queued','running') AND (worker_id=? OR worker_id IS NULL)", error, id, worker) == 1)
                accounts.release(user, id);
        });
    }
    public void recoverExpired() {
        Instant cutoff = Instant.now().minusSeconds(90);
        for (var row : db.queryForList("SELECT id,user_id,worker_id FROM pv_job WHERE status='running' AND heartbeat<?", Timestamp.from(cutoff))) {
            long user = ((Number) row.get("user_id")).longValue();
            tx.executeWithoutResult(s -> {
                accounts.lock(user);
                int changed = db.update("UPDATE pv_job SET status='failed',stage='执行进程已中断，可恢复',error='任务心跳超时',updated_at=CURRENT_TIMESTAMP WHERE id=? AND status='running' AND heartbeat<?", row.get("id"), Timestamp.from(cutoff));
                if (changed == 1) accounts.release(user, row.get("id").toString());
            });
        }
        for (var row : db.queryForList("SELECT id,user_id FROM pv_job WHERE status='queued' AND updated_at<?", Timestamp.from(Instant.now().minusSeconds(7200))))
            fail(((Number) row.get("user_id")).longValue(), row.get("id").toString(), "", "任务排队超时，请重新恢复");
    }

    public List<Map<String, Object>> history(long user) {
        return db.queryForList("SELECT * FROM pv_job WHERE user_id=? ORDER BY created_at DESC LIMIT 100", user).stream().map(r -> view(r, false)).toList();
    }
    public Map<String, Object> view(Map<String, Object> row, boolean admin) {
        String id = row.get("id").toString(); long user = ((Number) row.get("user_id")).longValue();
        String prefix = admin ? "/admin/api/jobs/" + user + "/" + id : "/api/jobs/" + id;
        boolean complete = "completed".equals(row.get("status"));
        Map<String, Object> data = new LinkedHashMap<>();
        for (String key : List.of("status", "progress", "stage", "error", "created_at", "updated_at", "resume_count")) data.put(key, row.get(key));
        data.put("job_id", id); data.put("user_id", user); data.put("input_name", "input.png");
        data.put("input_url", "/api/jobs/" + id + "/input");
        data.put("product", Map.of("category_group", Objects.toString(row.get("category"), "unknown"), "subcategory", Objects.toString(row.get("subcategory"), "待分析"), "product_name", Objects.toString(row.get("product_name"), "商品视觉任务")));
        data.put("result_url", complete ? "/api/jobs/" + id + "/result" : null);
        data.put("download_url", complete ? prefix + "/download" : null);
        data.put("download_transfer_url", complete && !admin ? "/api/download-transfer/" + tokens.issue(user, id) : null);
        data.put("download_transfer_expires_in", 600);
        List<Map<String, String>> images = new ArrayList<>();
        if (complete) {
            for (int i = 1; i <= 5; i++) images.add(Map.of("id", "display-%02d".formatted(i), "type", "display", "label", "商品展示图 " + i, "url", prefix + "/images/display-%02d".formatted(i)));
            images.add(Map.of("id", "final", "type", "final", "label", "商品信息长图", "url", prefix + "/images/final"));
        }
        data.put("images", images);
        data.put("can_resume", "failed".equals(row.get("status")));
        data.put("resume_url", "/api/jobs/" + id + "/resume");
        data.put("can_cancel", "queued".equals(row.get("status")));
        // Progress is persisted; GET and SSE never decode artifacts or invoke providers.
        Map<String, Object> steps = new LinkedHashMap<>();
        int progress = ((Number) row.get("progress")).intValue();
        steps.put("analysis", Map.of("label", "商品分析", "status", progress >= 15 ? "success" : "waiting"));
        Set<String> completedPanels = new HashSet<>(Arrays.asList(Objects.toString(row.get("completed_panels"), "").split(",")));
        for (int n = 1; n <= 5; n++) steps.put("display_%02d".formatted(n), Map.of("label", "展示图 " + n, "status", complete || completedPanels.contains(Integer.toString(n)) ? "success" : "waiting"));
        steps.put("long_image", Map.of("label", "长图合成", "status", complete ? "success" : "waiting"));
        data.put("steps", steps); return data;
    }
}
