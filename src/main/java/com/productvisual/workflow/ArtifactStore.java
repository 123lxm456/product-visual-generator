package com.productvisual.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.productvisual.common.BusinessException;
import com.productvisual.config.AppProperties;
import org.springframework.stereotype.Component;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Component
public class ArtifactStore {
    private final Path root;
    private final ObjectMapper json;
    public ArtifactStore(AppProperties config, ObjectMapper json) throws IOException {
        this.root = Path.of(config.outputRoot()).toAbsolutePath().normalize();
        this.json = json; Files.createDirectories(root);
    }
    public Path directory(long user, String job) {
        if (!job.matches("[a-f0-9]{32}")) throw new BusinessException(404, "JOB_NOT_FOUND", "任务不存在");
        return root.resolve("user-" + user).resolve(job);
    }
    public Path cache(long user, String fingerprint) throws IOException {
        Path dir = root.resolve("user-" + user).resolve(".analysis-cache");
        Files.createDirectories(dir); return dir.resolve(fingerprint + ".json");
    }
    public static String hash(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    public byte[] sanitize(byte[] bytes) throws IOException {
        if (bytes.length == 0 || bytes.length > 20 * 1024 * 1024) throw new BusinessException(413, "INVALID_UPLOAD", "图片大小必须在1字节至20MB之间");
        BufferedImage image = decode(bytes);
        image = orient(image, bytes);
        int w = image.getWidth(), h = image.getHeight();
        double scale = Math.min(1, 2048.0 / Math.max(w, h));
        BufferedImage clean = new BufferedImage(Math.max(1, (int) (w * scale)), Math.max(1, (int) (h * scale)), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = clean.createGraphics();
        g.setColor(Color.WHITE); g.fillRect(0, 0, clean.getWidth(), clean.getHeight());
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(image, 0, 0, clean.getWidth(), clean.getHeight(), null); g.dispose(); image.flush();
        ByteArrayOutputStream out = new ByteArrayOutputStream(); ImageIO.write(clean, "png", out); clean.flush();
        return out.toByteArray();
    }
    private BufferedImage orient(BufferedImage source, byte[] bytes) {
        int orientation = 1;
        try {
            var metadata = com.drew.imaging.ImageMetadataReader.readMetadata(new ByteArrayInputStream(bytes));
            var exif = metadata.getFirstDirectoryOfType(com.drew.metadata.exif.ExifIFD0Directory.class);
            if (exif != null && exif.containsTag(com.drew.metadata.exif.ExifIFD0Directory.TAG_ORIENTATION))
                orientation = exif.getInt(com.drew.metadata.exif.ExifIFD0Directory.TAG_ORIENTATION);
        } catch (Exception ignored) { /* Metadata is optional; image decoding has already succeeded. */ }
        if (orientation < 2 || orientation > 8) return source;
        int w = source.getWidth(), h = source.getHeight();
        BufferedImage target = new BufferedImage(orientation >= 5 ? h : w, orientation >= 5 ? w : h, BufferedImage.TYPE_INT_RGB);
        java.awt.geom.AffineTransform transform = switch (orientation) {
            case 2 -> new java.awt.geom.AffineTransform(-1,0,0,1,w,0);
            case 3 -> new java.awt.geom.AffineTransform(-1,0,0,-1,w,h);
            case 4 -> new java.awt.geom.AffineTransform(1,0,0,-1,0,h);
            case 5 -> new java.awt.geom.AffineTransform(0,1,1,0,0,0);
            case 6 -> new java.awt.geom.AffineTransform(0,1,-1,0,h,0);
            case 7 -> new java.awt.geom.AffineTransform(0,-1,-1,0,h,w);
            case 8 -> new java.awt.geom.AffineTransform(0,-1,1,0,0,w);
            default -> new java.awt.geom.AffineTransform();
        };
        Graphics2D g = target.createGraphics(); g.drawImage(source, transform, null); g.dispose(); source.flush(); return target;
    }
    public BufferedImage decode(byte[] data) throws IOException {
        try (ImageInputStream stream = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new BusinessException(400, "INVALID_IMAGE", "仅支持有效的 JPEG、PNG、WebP 图片");
            ImageReader reader = readers.next();
            try {
                String format = reader.getFormatName().toLowerCase();
                if (!format.matches("jpeg|jpg|png|webp")) throw new BusinessException(400, "INVALID_IMAGE", "不支持此图片格式");
                reader.setInput(stream, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels > 40000000 || pixels < 1) throw new BusinessException(400, "IMAGE_PIXELS", "图片像素超过4000万上限");
                return reader.read(0);
            } finally { reader.dispose(); }
        }
    }
    public boolean valid(Path path) {
        try { if (!Files.isRegularFile(path)) return false; BufferedImage image = decode(Files.readAllBytes(path)); image.flush(); return true; }
        catch (Exception e) { return false; }
    }
    public void write(Path path, byte[] bytes) throws IOException {
        Files.createDirectories(path.getParent());
        Path tmp = path.resolveSibling(path.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            Files.write(tmp, bytes);
            try { Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(tmp); }
    }
    public void writeJson(Path path, Object data) throws IOException { write(path, json.writerWithDefaultPrettyPrinter().writeValueAsBytes(data)); }
    public void writeImage(Path path, BufferedImage image) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(); ImageIO.write(image, "png", bytes); write(path, bytes.toByteArray());
    }
    public static String panel(int number) { return "panel-%02d.png".formatted(number); }

    public void mirror(Path path) throws IOException {
        BufferedImage src = ImageIO.read(path.toFile());
        int middle = src.getWidth() / 2;
        Graphics2D g = src.createGraphics();
        // Freeze the generated right half, then derive the left half from its pixels.
        BufferedImage half = new BufferedImage(src.getWidth() - middle, src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D h = half.createGraphics(); h.drawImage(src, -middle, 0, null); h.dispose();
        g.drawImage(half, middle, 0, 0, src.getHeight(), 0, 0, half.getWidth(), half.getHeight(), null);
        g.dispose(); half.flush(); writeImage(path, src); src.flush();
    }

    public void compose(Path dir, ProductSpec spec) throws IOException {
        int width = 900, panelHeight = 1350, copyHeight = 150;
        BufferedImage result = new BufferedImage(width, (panelHeight + copyHeight) * 5, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = result.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        for (int n = 1; n <= 5; n++) {
            BufferedImage image = ImageIO.read(dir.resolve(panel(n)).toFile());
            int y = (n - 1) * (panelHeight + copyHeight);
            g.setColor(new Color(247, 243, 235)); g.fillRect(0, y, width, panelHeight + copyHeight);
            double scale = Math.min(width / (double) image.getWidth(), panelHeight / (double) image.getHeight());
            int w = (int) (image.getWidth() * scale), h = (int) (image.getHeight() * scale);
            g.drawImage(image, (width - w) / 2, y + (panelHeight - h) / 2, w, h, null); image.flush();
            ProductSpec.Copy copy = spec.copy().get(n - 1);
            g.setColor(new Color(40, 37, 33)); g.setFont(new Font("SansSerif", Font.BOLD, 32));
            g.drawString(copy.title(), 32, y + panelHeight + 45);
            g.setFont(new Font("SansSerif", Font.PLAIN, 22));
            String[] lines = copy.body().split("\n");
            for (int line = 0; line < Math.min(2, lines.length); line++) g.drawString(lines[line], 32, y + panelHeight + 85 + 30 * line);
        }
        g.dispose(); writeImage(dir.resolve("product-long.png"), result); result.flush();
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(archive, java.nio.charset.StandardCharsets.UTF_8)) {
            for (int n = 1; n <= 6; n++) {
                String filename = n == 6 ? "product-long.png" : panel(n);
                zip.putNextEntry(new ZipEntry(filename)); Files.copy(dir.resolve(filename), zip); zip.closeEntry();
            }
        }
        write(dir.resolve("product-images.zip"), archive.toByteArray());
    }

    public boolean duplicates(Path a, Path b) throws IOException {
        BufferedImage x = ImageIO.read(a.toFile()), y = ImageIO.read(b.toFile());
        BufferedImage sx = new BufferedImage(33, 32, BufferedImage.TYPE_BYTE_GRAY), sy = new BufferedImage(33, 32, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D gx = sx.createGraphics(), gy = sy.createGraphics();
        gx.drawImage(x, 0, 0, 33, 32, null); gy.drawImage(y, 0, 0, 33, 32, null); gx.dispose(); gy.dispose(); x.flush(); y.flush();
        int different = 0; long absoluteDifference = 0;
        for (int row = 0; row < 32; row++) for (int col = 0; col < 32; col++) {
            int p = sx.getRaster().getSample(col, row, 0), q = sy.getRaster().getSample(col, row, 0);
            boolean dx = p > sx.getRaster().getSample(col + 1, row, 0), dy = q > sy.getRaster().getSample(col + 1, row, 0);
            if (dx != dy) different++; absoluteDifference += Math.abs(p - q);
        }
        sx.flush(); sy.flush(); return different <= 61 && absoluteDifference / 1024.0 < 12;
    }
}
