package com.productvisual.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.productvisual.workflow.ArtifactStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.io.ByteArrayOutputStream;

/** Explicit one-shot bridge; legacy JDBC is never part of the normal request path. */
@Component
@ConditionalOnProperty("app.legacy-url")
public class LegacyImporter implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(LegacyImporter.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ArtifactStore files;
    private final ObjectMapper json;
    @Value("${app.legacy-url}") private String url;
    @Value("${app.legacy-user:}") private String username;
    @Value("${app.legacy-password:}") private String password;
    @Value("${app.legacy-outputs:outputs}") private String legacyOutputs;
    public LegacyImporter(JdbcTemplate db, TransactionTemplate tx, ArtifactStore files, ObjectMapper json) { this.db = db; this.tx = tx; this.files = files; this.json = json; }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        try (Connection source = DriverManager.getConnection(url, username, password)) {
            if (url.startsWith("jdbc:mysql:")) source.setReadOnly(true);
            List<Map<String, Object>> users = read(source, "SELECT u.id,u.openid,u.status,u.created_at,u.updated_at,w.balance_cent,w.use_credits FROM users u LEFT JOIN wx_user w ON w.openid=u.openid");
            Map<String, Long> mappedUsers = new HashMap<>();
            Set<String> newUsers = new HashSet<>();
            tx.executeWithoutResult(s -> {
                for (var user : users) {
                    String openid = user.get("openid").toString();
                    if (db.queryForObject("SELECT COUNT(*) FROM pv_user WHERE openid=?", Integer.class, openid) == 0) {
                        db.update("INSERT INTO pv_user(openid,status,balance_cent,credits,created_at,last_login_at) VALUES(?,?,?,?,?,?)", openid, user.get("status"), number(user.get("balance_cent")), number(user.get("use_credits")), timestamp(user.get("created_at")), timestamp(user.get("updated_at")));
                        newUsers.add(openid);
                    }
                    mappedUsers.put(openid, db.queryForObject("SELECT id FROM pv_user WHERE openid=?", Long.class, openid));
                }
                // Never overwrite balances of existing Java accounts on repeated import.
                try {
                    for (var lot : read(source, "SELECT * FROM credit_lot")) {
                        String openid = lot.get("openid").toString();
                        if (newUsers.contains(openid)) db.update("INSERT INTO pv_credit_lot(order_id,user_id,remaining_uses,remaining_cent,created_at) VALUES(?,?,?,?,?)",
                                lot.get("order_id"), mappedUsers.get(openid), lot.get("remaining_uses"), lot.get("remaining_amount_cent"), timestamp(lot.get("created_at")));
                    }
                    for (String openid : newUsers) {
                        long user = mappedUsers.get(openid);
                        var account = db.queryForMap("SELECT * FROM pv_user WHERE id=?", user);
                        long sum = db.queryForObject("SELECT COALESCE(SUM(remaining_uses),0) FROM pv_credit_lot WHERE user_id=?", Long.class, user);
                        long cents = db.queryForObject("SELECT COALESCE(SUM(remaining_cent),0) FROM pv_credit_lot WHERE user_id=?", Long.class, user);
                        if (sum == 0 && number(account.get("credits")) > 0)
                            db.update("INSERT INTO pv_credit_lot(order_id,user_id,remaining_uses,remaining_cent) VALUES(?,?,?,?)", "legacy-" + user, user, account.get("credits"), account.get("balance_cent"));
                        else if (sum != number(account.get("credits")) || cents != number(account.get("balance_cent"))) throw new IllegalStateException("Legacy balance does not match credit lots");
                    }
                    for (var order : read(source, "SELECT * FROM pay_order")) {
                        String openid = Objects.toString(order.get("openid"), "");
                        Long user = mappedUsers.get(openid);
                        if (user == null || db.queryForObject("SELECT COUNT(*) FROM pv_order WHERE order_id=?", Integer.class, order.get("order_id")) > 0) continue;
                        boolean paid = number(order.get("pay_status")) == 1;
                        db.update("INSERT INTO pv_order(order_id,user_id,request_id,package_id,package_name,credits,total_fee,payment_mode,status,transaction_id,created_at,paid_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                                order.get("order_id"), user, "legacy-" + order.get("order_id"), Objects.toString(order.get("package_id"), "legacy"), Objects.toString(order.get("package_name"), "历史套餐"),
                                number(order.get("credits")), number(order.get("total_fee")), Objects.toString(order.get("payment_mode"), "native"), paid ? "paid" : "legacy", order.get("transaction_id"), timestamp(order.get("create_time")), paid ? timestamp(order.get("pay_time")) : null);
                    }
                    importJobs(source, mappedUsers);
                } catch (Exception e) { throw new IllegalStateException("Legacy import rolled back; source remains unchanged", e); }
            });
            LOG.info("legacy_import_completed users={} new_users={}", mappedUsers.size(), newUsers.size());
        }
    }
    private void importJobs(Connection source, Map<String, Long> users) throws Exception {
        Map<String, Long> oldIds = new HashMap<>();
        for (var user : read(source, "SELECT id,openid FROM users")) oldIds.put(user.get("id").toString(), users.get(user.get("openid").toString()));
        Map<String, Map<String, Object>> charges = new HashMap<>();
        for (var charge : read(source, "SELECT * FROM generation_charge")) charges.put(charge.get("job_id").toString(), charge);
        Path root = Path.of(legacyOutputs).toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) return;
        try (var walk = Files.walk(root, 3)) {
            for (Path metadata : walk.filter(p -> p.getFileName().toString().equals("job-state.json")).toList()) {
                JsonNode state = json.readTree(metadata.toFile()); String id = state.path("job_id").asText();
                Long user = oldIds.get(state.path("user_id").asText());
                if (user == null || !id.matches("[a-f0-9]{32}") || db.queryForObject("SELECT COUNT(*) FROM pv_job WHERE id=?", Integer.class, id) > 0) continue;
                Path original = metadata.getParent(), dir = files.directory(user, id);
                String inputName = state.path("input_name").asText("input.jpg");
                Path input = original.resolve(inputName).normalize();
                if (!input.getParent().equals(original) || !Files.isRegularFile(input)) throw new IllegalStateException("Legacy input is missing or unsafe");
                byte[] sanitized = files.sanitize(Files.readAllBytes(input)); files.write(dir.resolve("input.png"), sanitized);
                boolean complete = "completed".equals(state.path("status").asText());
                for (int n = 1; n <= 6; n++) {
                    String name = n == 6 ? "product-long.png" : ArtifactStore.panel(n);
                    Path image = original.resolve(name);
                    if (n == 6 && !Files.exists(image)) image = original.resolve("jewelry-long.png");
                    if (files.valid(image)) files.write(dir.resolve(name), Files.readAllBytes(image)); else complete = false;
                }
                if (complete) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    try (ZipOutputStream zip = new ZipOutputStream(out)) {
                        for (int n = 1; n <= 6; n++) { String name = n == 6 ? "product-long.png" : ArtifactStore.panel(n); zip.putNextEntry(new ZipEntry(name)); Files.copy(dir.resolve(name), zip); zip.closeEntry(); }
                    }
                    files.write(dir.resolve("product-images.zip"), out.toByteArray());
                }
                var charge = charges.getOrDefault(id, Map.of());
                String chargeStatus = complete || "completed".equals(charge.get("status")) ? "completed" : "released";
                db.update("INSERT INTO pv_job(id,user_id,request_id,input_hash,status,progress,stage,category,subcategory,product_name,charge_status,amount_cent,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        id, user, "legacy-" + id, ArtifactStore.hash(sanitized), complete ? "completed" : "failed", complete ? 100 : 0,
                        complete ? "历史任务导入完成" : "历史任务需按新版策略恢复", state.path("category_group").asText("unknown"),
                        state.path("subcategory").asText("历史商品"), state.path("product_name").asText("历史商品"), chargeStatus, number(charge.get("amount_cent")), timestamp(state.path("created_at").asText()), timestamp(state.path("updated_at").asText()));
            }
        }
    }
    private static long number(Object value) { return value instanceof Number n ? n.longValue() : 0; }
    private static Timestamp timestamp(Object value) {
        if (value instanceof Timestamp stamp) return stamp;
        if (value == null || value.toString().isBlank()) return Timestamp.from(java.time.Instant.now());
        String text = value.toString().replace(' ', 'T');
        try { return Timestamp.from(java.time.OffsetDateTime.parse(text).toInstant()); }
        catch (java.time.format.DateTimeParseException ignored) { return Timestamp.valueOf(java.time.LocalDateTime.parse(text)); }
    }
    private List<Map<String, Object>> read(Connection source, String sql) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (var statement = source.createStatement(); var rs = statement.executeQuery(sql)) {
            int count = rs.getMetaData().getColumnCount();
            while (rs.next()) { Map<String, Object> row = new HashMap<>(); for (int n = 1; n <= count; n++) row.put(rs.getMetaData().getColumnLabel(n), rs.getObject(n)); rows.add(row); }
        }
        return rows;
    }
}
