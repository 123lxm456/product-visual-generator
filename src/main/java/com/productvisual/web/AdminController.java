package com.productvisual.web;

import com.productvisual.common.BusinessException;
import com.productvisual.job.JobService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/admin/api")
@Validated
public class AdminController {
    private final JdbcTemplate db;
    private final JobService jobs;
    private final JobController artifacts;
    public AdminController(JdbcTemplate db, JobService jobs, JobController artifacts) { this.db = db; this.jobs = jobs; this.artifacts = artifacts; }

    @GetMapping("/users")
    Map<String, Object> users(@RequestParam(defaultValue="1") @Min(1) @Max(100000) int page,
            @RequestParam(name="page_size", defaultValue="20") @Min(1) @Max(100) int size,
            @RequestParam(defaultValue="") @Size(max=128) String search) {
        String like = "%" + search.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        var rows = db.queryForList("SELECT *,credits-reserved AS remaining_uses FROM pv_user WHERE openid LIKE ? ESCAPE '!' ORDER BY created_at DESC LIMIT ? OFFSET ?", like, size, (page-1)*size);
        int total = db.queryForObject("SELECT COUNT(*) FROM pv_user WHERE openid LIKE ? ESCAPE '!'", Integer.class, like);
        return page(rows, total, page, size);
    }
    @GetMapping("/jobs")
    Map<String, Object> jobs(@RequestParam(defaultValue="1") @Min(1) @Max(100000) int page,
            @RequestParam(name="page_size",defaultValue="20") @Min(1) @Max(100) int size) {
        return page(adminJobs(null, size, (page-1)*size), db.queryForObject("SELECT COUNT(*) FROM pv_job", Integer.class), page, size);
    }
    @GetMapping("/payments")
    Map<String, Object> payments(@RequestParam(defaultValue="1") @Min(1) @Max(100000) int page,
            @RequestParam(name="page_size",defaultValue="20") @Min(1) @Max(100) int size) {
        return page(paymentRows(null, size, (page-1)*size), db.queryForObject("SELECT COUNT(*) FROM pv_order", Integer.class), page, size);
    }
    @GetMapping("/users/{user}")
    Map<String, Object> user(@PathVariable long user) {
        var rows = db.queryForList("SELECT *,credits-reserved AS remaining_uses FROM pv_user WHERE id=?", user);
        if (rows.isEmpty()) throw new BusinessException(404, "USER_NOT_FOUND", "用户不存在");
        return Map.of("user", rows.getFirst(), "recent_jobs", adminJobs(user, 20, 0), "recent_payments", paymentRows(user, 20, 0),
                "payment_total", db.queryForObject("SELECT COUNT(*) FROM pv_order WHERE user_id=?", Integer.class, user));
    }
    private List<Map<String, Object>> adminJobs(Long user, int limit, int offset) {
        String sql = "SELECT j.*,u.openid FROM pv_job j JOIN pv_user u ON u.id=j.user_id" + (user == null ? "" : " WHERE j.user_id=?") + " ORDER BY j.created_at DESC LIMIT ? OFFSET ?";
        var rows = user == null ? db.queryForList(sql, limit, offset) : db.queryForList(sql, user, limit, offset);
        return rows.stream().map(r -> { var view = jobs.view(r, true); view.put("openid", r.get("openid")); return view; }).toList();
    }
    private List<Map<String, Object>> paymentRows(Long user, int limit, int offset) {
        String sql = "SELECT o.order_id,u.openid,o.package_id,o.package_name,o.credits,o.total_fee,o.status AS order_status,o.created_at AS create_time,o.paid_at AS pay_time FROM pv_order o JOIN pv_user u ON u.id=o.user_id"
                + (user == null ? "" : " WHERE o.user_id=?") + " ORDER BY o.created_at DESC LIMIT ? OFFSET ?";
        return user == null ? db.queryForList(sql, limit, offset) : db.queryForList(sql, user, limit, offset);
    }
    private Map<String, Object> page(List<?> rows, int total, int page, int size) { return Map.of("items", rows, "total", total, "page", page, "page_size", size); }
    @GetMapping("/jobs/{user}/{id}/images/{image}")
    ResponseEntity<FileSystemResource> image(@PathVariable long user, @PathVariable String id, @PathVariable String image) { return artifacts.image(user, id, image); }
    @GetMapping("/jobs/{user}/{id}/download")
    ResponseEntity<FileSystemResource> download(@PathVariable long user, @PathVariable String id) { return artifacts.download(user, id); }
}
