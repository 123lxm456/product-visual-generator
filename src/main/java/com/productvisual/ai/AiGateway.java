package com.productvisual.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.productvisual.common.BusinessException;
import com.productvisual.config.AppProperties;
import com.productvisual.workflow.ArtifactStore;
import com.productvisual.workflow.ProductSpec;
import com.productvisual.workflow.StrategyCatalog;
import jakarta.validation.Validator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class AiGateway {
    private static final Logger LOG = LoggerFactory.getLogger(AiGateway.class);
    private final AppProperties config;
    private final ObjectMapper json;
    private final Validator validator;
    private final ArtifactStore files;
    private final StrategyCatalog catalog;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final Semaphore permits;
    private final AtomicInteger failures = new AtomicInteger();
    private final AtomicLong openUntil = new AtomicLong();
    public AiGateway(AppProperties config, ObjectMapper json, Validator validator, ArtifactStore files, StrategyCatalog catalog) {
        this.config = config; this.json = json; this.validator = validator; this.files = files; this.catalog = catalog;
        this.permits = new Semaphore(config.aiParallelism(), true);
    }

    public ProductSpec analyze(Path input) throws Exception {
        return analyze(List.of(input));
    }
    public ProductSpec analyze(List<Path> inputs) throws Exception {
        if (config.mockAi()) return mockSpec();
        String instructions = "You inspect a primary sale product from pixels. Return JSON ONLY with exactly: "
                + "category (one catalog ID), subcategory, name (Simplified Chinese <=60 chars), item_count (positive integer), "
                + "description (English topology/quantity/shape/proportions/colors/visible branding <=2000 chars), "
                + "materials (nonempty string array), details (nonempty observed construction details array), "
                + "preserve (nonempty identity constraints array), excluded_context (background props array), "
                + "visibility_limits (source-hidden or cropped parts array). Do not invent hidden geometry or unobservable properties. "
                + "copy: exactly five objects {title: Chinese <=16 chars, body: exactly two Chinese lines separated by newline, each <=24 chars}. "
                + "Copy must be grounded in visible evidence, no invented material purity, claims, prices, brands or certifications. "
                + "Image 1 is the product authority; an optional image 2 is a close-up of the same product, only for observed details. Catalog and panel purposes: " + catalog.promptCatalog();
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                ProductSpec spec = json.treeToValue(chat(instructions, inputs), ProductSpec.class);
                validate(spec); catalog.strategy(spec.category()); return spec;
            } catch (BusinessException e) { throw e; }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw e; }
            catch (Exception e) { /* Retry malformed structured model output once. */ }
        }
        throw new BusinessException(502, "INVALID_ANALYSIS", "商品分析结果不符合业务约束，请重试");
    }

    public void validate(ProductSpec spec) {
        if (spec == null || !validator.validate(spec).isEmpty()) throw new IllegalArgumentException("Invalid product analysis");
        for (ProductSpec.Copy copy : spec.copy()) {
            String[] lines = copy.body().split("\n", -1);
            if (lines.length != 2 || Arrays.stream(lines).anyMatch(s -> s.isBlank() || s.length() > 24))
                throw new IllegalArgumentException("Copy must fit two lines");
        }
    }

    public void generate(Path input, String prompt, int panel, Path target) throws Exception {
        generate(List.of(input), prompt, panel, target);
    }
    public void generate(List<Path> inputs, String prompt, int panel, Path target) throws Exception {
        if (config.mockAi()) { mockImage(inputs.getFirst(), panel, target); return; }
        String boundary = "visual-" + UUID.randomUUID();
        var parts = new ArrayList<HttpRequest.BodyPublisher>();
        Map<String, String> fields = Map.of("model", config.imageModel(), "prompt", prompt,
                "size", "1024x1536", "quality", "high", "output_format", "png");
        for (var field : fields.entrySet()) parts.add(HttpRequest.BodyPublishers.ofString("--" + boundary
                + "\r\nContent-Disposition: form-data; name=\"" + field.getKey() + "\"\r\n\r\n" + field.getValue() + "\r\n"));
        for (Path input : inputs) {
            parts.add(HttpRequest.BodyPublishers.ofString("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + (inputs.size() == 1 ? "image" : "image[]")
                    + "\"; filename=\"" + input.getFileName() + "\"\r\nContent-Type: image/png\r\n\r\n"));
            parts.add(HttpRequest.BodyPublishers.ofFile(input)); parts.add(HttpRequest.BodyPublishers.ofString("\r\n"));
        }
        parts.add(HttpRequest.BodyPublishers.ofString("--" + boundary + "--\r\n"));
        HttpRequest request = HttpRequest.newBuilder(endpoint(config.imageUrl(), "/images/edits"))
                .timeout(Duration.ofSeconds(config.aiTimeoutSeconds())).header("Authorization", "Bearer " + config.imageKey())
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.concat(parts.toArray(HttpRequest.BodyPublisher[]::new))).build();
        JsonNode data = request(request);
        String encoded = data.path("data").path(0).path("b64_json").asText();
        if (encoded.isBlank()) throw new BusinessException(502, "INVALID_IMAGE_RESPONSE", "图片服务未返回有效图片数据");
        byte[] bytes = Base64.getDecoder().decode(encoded);
        BufferedImage image = files.decode(bytes); image.flush();
        files.write(target, bytes);
    }

    public Set<Integer> assess(Path input, Path dir, ProductSpec spec) throws Exception {
        Set<Integer> rejected = new TreeSet<>();
        for (int a = 1; a <= 5; a++) for (int b = a + 1; b <= 5; b++)
            if (files.duplicates(dir.resolve(ArtifactStore.panel(a)), dir.resolve(ArtifactStore.panel(b)))) rejected.add(b);
        if (config.mockAi()) return rejected;
        List<Path> images = new ArrayList<>(List.of(input));
        for (int n = 1; n <= 5; n++) images.add(dir.resolve(ArtifactStore.panel(n)));
        JsonNode verdict = chat("Inspect image1 as sole product authority, images2-6 are panels1-5. "
                + "Strictly compare exact count, topology, silhouette, observed components, logo placement, material and color, "
                + "plausible anatomy/physics and mirror symmetry when present. Never require source-hidden structure. "
                + "Return JSON {panels:[{number:1..5, fidelity:0..1, composition:0..1, identity_exact:boolean, physically_valid:boolean, mirror_consistent:boolean}]} "
                + "exactly 5 unique numbered results. A modified identity must score <=0.79. Evidence: " + json.writeValueAsString(spec), images);
        JsonNode panels = verdict.path("panels");
        if (!panels.isArray() || panels.size() != 5) throw new IllegalArgumentException("Incomplete quality verdict");
        Set<Integer> seen = new HashSet<>();
        for (JsonNode p : panels) {
            int n = p.path("number").asInt();
            if (n < 1 || n > 5 || !seen.add(n)) throw new IllegalArgumentException("Invalid quality panel number");
            for (String field : List.of("fidelity", "composition"))
                if (!p.path(field).isNumber() || p.path(field).asDouble() < 0 || p.path(field).asDouble() > 1) throw new IllegalArgumentException("Invalid quality score");
            for (String field : List.of("identity_exact", "physically_valid", "mirror_consistent"))
                if (!p.path(field).isBoolean()) throw new IllegalArgumentException("Invalid quality verdict");
            if (p.path("fidelity").asDouble() < .94 || p.path("composition").asDouble() < .8
                    || !p.path("identity_exact").asBoolean() || !p.path("physically_valid").asBoolean()
                    || !p.path("mirror_consistent").asBoolean()) rejected.add(n);
        }
        files.writeJson(dir.resolve("quality-verdict.json"), verdict);
        return rejected;
    }

    private JsonNode chat(String instructions, List<Path> images) throws Exception {
        List<Object> content = new ArrayList<>(); content.add(Map.of("type", "text", "text", instructions));
        for (Path image : images) content.add(Map.of("type", "image_url", "image_url", Map.of("url",
                "data:image/png;base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(image)))));
        byte[] body = json.writeValueAsBytes(Map.of("model", config.visionModel(), "temperature", .1,
                "response_format", Map.of("type", "json_object"), "messages", List.of(Map.of("role", "user", "content", content))));
        HttpRequest request = HttpRequest.newBuilder(endpoint(config.visionUrl(), "/chat/completions"))
                .timeout(Duration.ofSeconds(config.aiTimeoutSeconds())).header("Authorization", "Bearer " + config.visionKey())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        String answer = request(request).path("choices").path(0).path("message").path("content").asText().strip();
        if (answer.startsWith("```")) answer = answer.replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "");
        return json.readTree(answer);
    }

    private JsonNode request(HttpRequest request) throws Exception {
        for (int attempt = 1; attempt <= config.aiAttempts(); attempt++) {
            if (openUntil.get() > System.currentTimeMillis()) throw new BusinessException(503, "AI_CIRCUIT_OPEN", "模型服务暂不可用，请稍后恢复任务");
            if (!permits.tryAcquire(config.aiTimeoutSeconds(), java.util.concurrent.TimeUnit.SECONDS))
                throw new BusinessException(503, "AI_BUSY", "模型服务繁忙，请稍后重试");
            long started = System.nanoTime();
            int status = 0;
            int retryAfter = 0;
            try {
                var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream()); status = response.statusCode();
                try (var stream = response.body()) {
                    if (status >= 200 && status < 300) {
                        byte[] bytes = stream.readNBytes(40 * 1024 * 1024 + 1);
                        if (bytes.length > 40 * 1024 * 1024) throw new BusinessException(502, "AI_RESPONSE_SIZE", "模型响应超过大小限制");
                        failures.set(0); return json.readTree(bytes);
                    }
                }
                if (status != 429 && status < 500) throw new BusinessException(502, "AI_REQUEST_REJECTED", "模型服务拒绝请求，请检查服务配置");
                try { retryAfter = Math.min(30, Integer.parseInt(response.headers().firstValue("Retry-After").orElse("0"))); }
                catch (NumberFormatException ignored) { }
            } catch (IOException e) { /* Retry transport failures only; provider bodies are never logged. */ }
            finally {
                permits.release();
                LOG.info("ai_call endpoint={} attempt={} status={} duration_ms={}", request.uri().getPath(), attempt, status, (System.nanoTime() - started) / 1000000);
            }
            if (failures.incrementAndGet() >= 5) { openUntil.set(System.currentTimeMillis() + 30000); failures.set(0); }
            if (attempt < config.aiAttempts()) Thread.sleep(Math.max(retryAfter * 1000L, (1L << attempt) * 500 + new Random().nextInt(300)));
        }
        throw new BusinessException(502, "AI_UNAVAILABLE", "模型服务超时或暂时不可用，可稍后恢复任务");
    }

    private URI endpoint(String base, String path) {
        URI uri = URI.create(base.replaceAll("/+$", "") + path);
        if (!config.development() && !"https".equals(uri.getScheme())) throw new IllegalArgumentException("AI endpoint requires HTTPS");
        return uri;
    }

    private ProductSpec mockSpec() {
        var copies = java.util.stream.IntStream.rangeClosed(1, 5).mapToObj(i -> new ProductSpec.Copy("商品展示" + i, "本地演示生成效果\n真实生成请配置模型服务")).toList();
        return new ProductSpec("other_non_apparel", "演示商品", "本地演示商品", 1,
                "Demo product based on source image; no semantic recognition performed", List.of("visible source material"),
                List.of("source pixels"), List.of("retain source geometry"), List.of(), List.of(), copies);
    }

    private void mockImage(Path input, int panel, Path target) throws IOException {
        BufferedImage source = ImageIOHelper.read(input), output = new BufferedImage(600, 900, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = output.createGraphics();
        int background = new int[]{35,80,130,180,235}[panel-1];
        g.setColor(new Color(background,background,background)); g.fillRect(0, 0, 600, 900);
        int width = 340 + panel * 25, height = (int) (width * source.getHeight() / (double) source.getWidth());
        if (height > 640) { width = width * 640 / height; height = 640; }
        g.drawImage(source, (600 - width) / 2 + (panel % 2 == 0 ? 20 : -20), 80 + panel * 12, width, height, null);
        g.setColor(background < 130 ? Color.WHITE : Color.DARK_GRAY); g.setFont(new Font("SansSerif", Font.BOLD, 22)); g.drawString("DEMO - PANEL " + panel, 24, 850);
        g.dispose(); source.flush(); files.writeImage(target, output); output.flush();
    }
    private static class ImageIOHelper {
        static BufferedImage read(Path path) throws IOException { return javax.imageio.ImageIO.read(path.toFile()); }
    }
}
