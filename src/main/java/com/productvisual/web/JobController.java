package com.productvisual.web;

import com.productvisual.common.BusinessException;
import com.productvisual.job.JobService;
import com.productvisual.security.TransferTokens;
import com.productvisual.workflow.ArtifactStore;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpSession;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@RestController
public class JobController {
    private final JobService jobs;
    private final ArtifactStore files;
    private final TransferTokens tokens;
    private final ExecutorService streams = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots = new Semaphore(128);
    private final Map<Long, AtomicInteger> subscribers = new ConcurrentHashMap<>();
    public JobController(JobService jobs, ArtifactStore files, TransferTokens tokens) { this.jobs = jobs; this.files = files; this.tokens = tokens; }

    @PostMapping(value="/api/jobs", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, Object> create(@RequestParam MultipartFile image, @RequestParam(required=false) MultipartFile detail,
            @RequestParam(required=false) MultipartFile style, @RequestHeader("Idempotency-Key") String requestId, HttpSession session) throws Exception {
        return jobs.create(AuthController.uid(session), requestId, image::getBytes, detail == null || detail.isEmpty() ? null : detail::getBytes,
                style == null || style.isEmpty() ? null : style::getBytes);
    }
    @GetMapping("/api/jobs/{id}")
    Map<String, Object> status(@PathVariable String id, HttpSession session) { return jobs.view(jobs.require(AuthController.uid(session), id), false); }
    @PostMapping("/api/jobs/{id}/resume") @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, Object> resume(@PathVariable String id, HttpSession session) { return jobs.resume(AuthController.uid(session), id); }
    @PostMapping("/api/jobs/{id}/cancel")
    Map<String, Object> cancel(@PathVariable String id, HttpSession session) { return jobs.cancel(AuthController.uid(session), id); }

    @GetMapping(value="/api/jobs/{id}/events", produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter events(@PathVariable String id, HttpSession session) {
        long user = AuthController.uid(session); jobs.require(user, id);
        AtomicInteger count = subscribers.computeIfAbsent(user, k -> new AtomicInteger());
        if (count.incrementAndGet() > 3) { count.decrementAndGet(); throw new BusinessException(429, "SSE_LIMIT", "同时打开的进度页面过多"); }
        if (!slots.tryAcquire()) { count.decrementAndGet(); throw new BusinessException(429, "SSE_LIMIT", "进度订阅繁忙"); }
        SseEmitter emitter = new SseEmitter(300000L);
        AtomicBoolean closed = new AtomicBoolean();
        Runnable close = () -> { if (closed.compareAndSet(false, true)) { slots.release(); count.decrementAndGet(); } };
        emitter.onCompletion(close); emitter.onTimeout(close); emitter.onError(e -> close.run());
        streams.submit(() -> {
            try {
                long deadline = System.currentTimeMillis() + 295000;
                while (!closed.get() && System.currentTimeMillis() < deadline) {
                    var state = jobs.view(jobs.require(user, id), false); emitter.send(state);
                    if (java.util.List.of("completed", "failed", "cancelled").contains(state.get("status"))) break;
                    Thread.sleep(2000);
                }
                emitter.complete();
            } catch (Exception e) { emitter.completeWithError(e); }
            finally { close.run(); }
        });
        return emitter;
    }
    @GetMapping("/api/jobs/{id}/input")
    ResponseEntity<FileSystemResource> input(@PathVariable String id, HttpSession session) {
        long user = AuthController.uid(session); jobs.require(user, id); return resource(files.directory(user, id).resolve("input.png"), false);
    }
    @GetMapping("/api/jobs/{id}/result")
    ResponseEntity<FileSystemResource> result(@PathVariable String id, HttpSession session) { return image(AuthController.uid(session), id, "final"); }
    @GetMapping("/api/jobs/{id}/images/{image}")
    ResponseEntity<FileSystemResource> image(@PathVariable String id, @PathVariable String image, HttpSession session) { return image(AuthController.uid(session), id, image); }
    @GetMapping("/api/jobs/{id}/download")
    ResponseEntity<FileSystemResource> download(@PathVariable String id, HttpSession session) { return download(AuthController.uid(session), id); }

    public ResponseEntity<FileSystemResource> image(long user, String id, String image) {
        completed(user, id);
        String filename;
        if (image.equals("final")) filename = "product-long.png";
        else if (image.matches("display-0[1-5]")) filename = ArtifactStore.panel(Integer.parseInt(image.substring(8)));
        else throw new BusinessException(404, "IMAGE_NOT_FOUND", "图片不存在");
        return resource(files.directory(user, id).resolve(filename), false);
    }
    public ResponseEntity<FileSystemResource> download(long user, String id) {
        completed(user, id); return resource(files.directory(user, id).resolve("product-images.zip"), true);
    }
    private void completed(long user, String id) {
        if (!"completed".equals(jobs.require(user, id).get("status"))) throw new BusinessException(409, "JOB_INCOMPLETE", "任务尚未完成");
    }
    private ResponseEntity<FileSystemResource> resource(Path path, boolean attachment) {
        if (!Files.isRegularFile(path)) throw new BusinessException(404, "ARTIFACT_MISSING", "任务文件不存在，请联系管理员");
        return ResponseEntity.ok().contentType(attachment ? MediaType.parseMediaType("application/zip") : MediaType.IMAGE_PNG)
                .header(HttpHeaders.CONTENT_DISPOSITION, (attachment ? ContentDisposition.attachment() : ContentDisposition.inline()).filename(path.getFileName().toString(), StandardCharsets.UTF_8).build().toString())
                .body(new FileSystemResource(path));
    }
    @PostMapping("/api/jobs/{id}/download-transfer")
    Map<String, Object> transfer(@PathVariable String id, HttpSession session) {
        long user = AuthController.uid(session); completed(user, id);
        return Map.of("transfer_url", "/api/download-transfer/" + tokens.issue(user, id), "expires_in", 600);
    }
    @GetMapping("/api/download-transfer/{token}")
    ResponseEntity<FileSystemResource> transferred(@PathVariable String token) { String[] data = tokens.verify(token); return download(Long.parseLong(data[0]), data[1]); }
    @GetMapping(value="/download-open/{token}", produces=MediaType.TEXT_HTML_VALUE)
    String open(@PathVariable String token) {
        tokens.verify(token);
        return "<!doctype html><html lang='zh-CN'><meta charset='UTF-8'><meta name='viewport' content='width=device-width'><title>下载商品图片</title><body><p>微信中如无法下载，请通过菜单选择在浏览器打开。</p><a href='/api/download-transfer/" + token + "'>下载六图 ZIP</a></body></html>";
    }
    @PreDestroy void stop() { streams.shutdownNow(); }
}
