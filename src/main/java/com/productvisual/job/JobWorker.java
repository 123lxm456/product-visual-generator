package com.productvisual.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.productvisual.account.AccountService;
import com.productvisual.ai.AiGateway;
import com.productvisual.common.BusinessException;
import com.productvisual.config.AppProperties;
import com.productvisual.workflow.ArtifactStore;
import com.productvisual.workflow.ProductSpec;
import com.productvisual.workflow.StrategyCatalog;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

@Component
public class JobWorker {
    private static final Logger LOG = LoggerFactory.getLogger(JobWorker.class);
    private final JobService jobs;
    private final JdbcTemplate db;
    private final AccountService accounts;
    private final ArtifactStore files;
    private final AiGateway ai;
    private final StrategyCatalog catalog;
    private final ObjectMapper json;
    private final AppProperties config;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Running> running = new ConcurrentHashMap<>();
    private volatile boolean stopping;
    private record Running(long user, String lease, Instant started, Future<?> future) { }

    public JobWorker(JobService jobs, JdbcTemplate db, AccountService accounts, ArtifactStore files, AiGateway ai, StrategyCatalog catalog, ObjectMapper json, AppProperties config) {
        this.jobs = jobs; this.db = db; this.accounts = accounts; this.files = files; this.ai = ai; this.catalog = catalog; this.json = json; this.config = config;
    }

    @Scheduled(fixedDelay = 500)
    void dispatch() {
        if (stopping) return;
        running.entrySet().removeIf(e -> e.getValue().future.isDone());
        while (running.size() < config.workers()) {
            String lease = UUID.randomUUID().toString();
            Map<String, Object> job = jobs.claim(lease);
            if (job == null) break;
            String id = job.get("id").toString(); long user = ((Number) job.get("user_id")).longValue();
            Future<?> future = executor.submit(() -> execute(user, id, lease));
            running.put(id, new Running(user, lease, Instant.now(), future));
        }
    }

    @Scheduled(fixedDelay = 10000)
    void heartbeat() {
        for (var entry : running.entrySet()) {
            Running work = entry.getValue();
            if (work.future.isDone()) continue;
            if (Instant.now().isAfter(work.started.plusSeconds(config.jobTimeoutSeconds()))) {
                work.future.cancel(true); jobs.fail(work.user, entry.getKey(), work.lease, "任务执行超时，可稍后恢复");
            } else db.update("UPDATE pv_job SET heartbeat=CURRENT_TIMESTAMP WHERE id=? AND worker_id=? AND status='running'", entry.getKey(), work.lease);
        }
        jobs.recoverExpired();
    }

    private void execute(long user, String id, String lease) {
        try {
            workflow(user, id, lease);
            accounts.complete(user, id, lease);
            LOG.info("job_completed job_id={} user_id={}", id, user);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            String message = e instanceof BusinessException ? e.getMessage() : "生成流程失败，请稍后恢复任务";
            jobs.fail(user, id, lease, message);
            LOG.warn("job_failed job_id={} type={}", id, e.getClass().getSimpleName());
        }
    }

    private void workflow(long user, String id, String lease) throws Exception {
        Path dir = files.directory(user, id), input = dir.resolve("input.png");
        List<Path> analysisImages = new ArrayList<>(List.of(input));
        if (files.valid(dir.resolve("detail.png"))) analysisImages.add(dir.resolve("detail.png"));
        String imageHashes = "";
        for (Path reference : analysisImages) imageHashes += ArtifactStore.hash(Files.readAllBytes(reference));
        String fingerprint = ArtifactStore.hash((imageHashes + ":analysis-v1:" + config.mockAi() + ":" + config.visionUrl() + ":" + config.visionModel() + ":" + catalog.promptCatalog()).getBytes(StandardCharsets.UTF_8));
        Path cache = files.cache(user, fingerprint);
        ProductSpec spec = null;
        if (Files.isRegularFile(cache)) {
            try { spec = json.readValue(cache.toFile(), ProductSpec.class); ai.validate(spec); }
            catch (Exception ignored) { Files.deleteIfExists(cache); }
        }
        if (spec == null) { spec = ai.analyze(analysisImages); files.writeJson(cache, spec); }
        files.writeJson(dir.resolve("product-spec.json"), spec);
        var strategy = catalog.strategy(spec.category());
        db.update("UPDATE pv_job SET category=?,subcategory=?,product_name=? WHERE id=? AND worker_id=? AND status='running'", spec.category(), spec.subcategory(), spec.name(), id, lease);
        jobs.progress(id, lease, 15, "分析完成，构建展示方案");
        files.writeJson(dir.resolve("display-plan.json"), strategy);
        Map<Integer, String> prompts = new LinkedHashMap<>();
        for (int n = 1; n <= 5; n++) prompts.put(n, catalog.prompt(spec, strategy.path("panels").path(n - 1), n));
        List<Path> generationImages = new ArrayList<>(analysisImages);
        if ("jewelry".equals(spec.category()) && files.valid(dir.resolve("style.png"))) {
            generationImages.add(dir.resolve("style.png"));
            prompts.replaceAll((number, prompt) -> prompt + " The last image is a STYLE reference only: use its broad lighting and layout grammar, never copy its product, logo, text, anatomy or accessories. Earlier images exclusively define product identity.");
        }
        String styleHash = generationImages.contains(dir.resolve("style.png")) ? ArtifactStore.hash(Files.readAllBytes(dir.resolve("style.png"))) : "";
        String manifest = ArtifactStore.hash((fingerprint + styleHash + json.writeValueAsString(prompts) + config.imageUrl() + config.imageModel() + ":render-v1").getBytes(StandardCharsets.UTF_8));
        boolean same = Files.isRegularFile(dir.resolve("generation-manifest.json"))
                && manifest.equals(json.readTree(dir.resolve("generation-manifest.json").toFile()).path("fingerprint").asText());
        if (!same) {
            for (int n = 1; n <= 5; n++) Files.deleteIfExists(dir.resolve(ArtifactStore.panel(n)));
            Files.deleteIfExists(dir.resolve("quality-approved.json"));
        }
        files.writeJson(dir.resolve("generation-manifest.json"), Map.of("fingerprint", manifest));
        for (var prompt : prompts.entrySet()) files.write(dir.resolve("prompts/panel-%02d.txt".formatted(prompt.getKey())), prompt.getValue().getBytes(StandardCharsets.UTF_8));
        Set<Integer> pending = new TreeSet<>();
        for (int n = 1; n <= 5; n++) if (!files.valid(dir.resolve(ArtifactStore.panel(n)))) pending.add(n);
        Set<Integer> complete = new TreeSet<>(Set.of(1,2,3,4,5)); complete.removeAll(pending);
        jobs.checkpoints(id, lease, complete);
        String approvedHash = "";
        if (pending.isEmpty() && Files.isRegularFile(dir.resolve("quality-approved.json")))
            approvedHash = json.readTree(dir.resolve("quality-approved.json").toFile()).path("content_hash").asText();
        boolean approved = pending.isEmpty() && !approvedHash.isEmpty() && approvedHash.equals(panelHash(dir, manifest));
        for (int round = 1; round <= config.semanticAttempts(); round++) {
            if (approved) break;
            if (!pending.isEmpty()) {
                List<Callable<Void>> calls = new ArrayList<>();
                for (int n : pending) calls.add(() -> {
                    checkLease(id, lease);
                    Path target = dir.resolve("work/" + lease + "/" + ArtifactStore.panel(n));
                    ai.generate(generationImages, prompts.get(n), n, target);
                    if ("mirror".equals(strategy.path("panels").path(n - 1).path("id").asText())) files.mirror(target);
                    checkLease(id, lease);
                    jobs.publish(user, id, lease, target, ArtifactStore.panel(n));
                    Files.deleteIfExists(target);
                    return null;
                });
                // Scope waits for every child before publishing failure, so resume cannot overlap old writes.
                try (ExecutorService panels = Executors.newVirtualThreadPerTaskExecutor()) {
                    List<Future<Void>> results = panels.invokeAll(calls);
                    for (Future<Void> result : results) result.get();
                }
            }
            jobs.progress(id, lease, 75, "校验商品一致性和五图重复度");
            pending = ai.assess(input, dir, spec);
            if (pending.isEmpty()) break;
            complete = new TreeSet<>(Set.of(1,2,3,4,5)); complete.removeAll(pending); jobs.checkpoints(id, lease, complete);
            for (int n : pending) Files.deleteIfExists(dir.resolve(ArtifactStore.panel(n)));
            files.writeJson(dir.resolve("quality-rejected.json"), pending);
            if (round == config.semanticAttempts()) throw new BusinessException(422, "QUALITY_REJECTED", "部分展示图未通过质量检查，可恢复后仅补齐失败图片");
        }
        files.writeJson(dir.resolve("quality-approved.json"), Map.of("fingerprint", manifest, "content_hash", panelHash(dir, manifest)));
        jobs.progress(id, lease, 90, "合成商品长图并打包");
        checkLease(id, lease);
        Path composed = dir.resolve("work/" + lease + "/compose");
        Files.createDirectories(composed);
        for (int n = 1; n <= 5; n++) Files.copy(dir.resolve(ArtifactStore.panel(n)), composed.resolve(ArtifactStore.panel(n)), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        files.compose(composed, spec);
        jobs.publish(user, id, lease, composed.resolve("product-long.png"), "product-long.png");
        jobs.publish(user, id, lease, composed.resolve("product-images.zip"), "product-images.zip");
        Path work = dir.resolve("work");
        if (Files.isDirectory(work)) {
            try (var walk = Files.walk(work)) {
                for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private String panelHash(Path dir, String manifest) throws Exception {
        StringBuilder value = new StringBuilder(manifest);
        for (int n=1;n<=5;n++) value.append(ArtifactStore.hash(Files.readAllBytes(dir.resolve(ArtifactStore.panel(n)))));
        return ArtifactStore.hash(value.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void checkLease(String id, String lease) throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (db.queryForObject("SELECT COUNT(*) FROM pv_job WHERE id=? AND worker_id=? AND status='running'", Integer.class, id, lease) != 1)
            throw new BusinessException(409, "LEASE_LOST", "执行权已失效");
    }

    @PreDestroy
    void stop() {
        stopping = true;
        running.values().forEach(r -> r.future.cancel(true));
        executor.shutdown();
        try { executor.awaitTermination(20, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        running.forEach((id, r) -> jobs.fail(r.user, id, r.lease, "服务已重启，可恢复任务"));
    }
}
