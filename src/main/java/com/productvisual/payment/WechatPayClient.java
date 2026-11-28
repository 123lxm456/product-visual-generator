package com.productvisual.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.qrcode.QRCodeWriter;
import com.productvisual.common.BusinessException;
import com.productvisual.config.AppProperties;
import org.springframework.stereotype.Component;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.*;

@Component
public class WechatPayClient {
    private final AppProperties config;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    public WechatPayClient(AppProperties config, ObjectMapper json) { this.config = config; this.json = json; }

    public Map<String, Object> create(Map<String, Object> order, String openid) throws Exception {
        if (config.merchantId().isBlank()) throw new BusinessException(503, "PAYMENT_UNCONFIGURED", "尚未配置微信支付商户");
        String mode = order.get("payment_mode").toString();
        String path = "/v3/pay/transactions/" + mode;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("appid", config.wechatAppId()); body.put("mchid", config.merchantId());
        body.put("description", "商品视觉生成 - " + order.get("package_name"));
        body.put("out_trade_no", order.get("order_id")); body.put("notify_url", config.publicUrl() + "/api/payment/notify");
        body.put("amount", Map.of("total", order.get("total_fee"), "currency", "CNY"));
        if (mode.equals("jsapi")) body.put("payer", Map.of("openid", openid));
        JsonNode result = exchange("POST", path, json.writeValueAsString(body));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("order_no", order.get("order_id")); payload.put("payment_mode", mode);
        if (mode.equals("native")) {
            String url = result.path("code_url").asText();
            if (!url.startsWith("weixin://")) throw new IllegalArgumentException("Missing code_url");
            payload.put("qr_data_uri", qr(url));
        } else {
            String prepay = result.path("prepay_id").asText();
            if (prepay.isBlank()) throw new IllegalArgumentException("Missing prepay_id");
            String timestamp = Long.toString(System.currentTimeMillis() / 1000), nonce = UUID.randomUUID().toString();
            String pack = "prepay_id=" + prepay;
            payload.put("payment", Map.of("appId", config.wechatAppId(), "timeStamp", timestamp, "nonceStr", nonce,
                    "package", pack, "signType", "RSA", "paySign", sign(config.wechatAppId() + "\n" + timestamp + "\n" + nonce + "\n" + pack + "\n")));
        }
        return payload;
    }

    public JsonNode query(String order) throws Exception {
        return exchange("GET", "/v3/pay/transactions/out-trade-no/" + order + "?mchid=" + config.merchantId(), "");
    }

    private JsonNode exchange(String method, String path, String body) throws Exception {
        String nonce = UUID.randomUUID().toString(), timestamp = Long.toString(System.currentTimeMillis() / 1000);
        String signature = sign(method + "\n" + path + "\n" + timestamp + "\n" + nonce + "\n" + body + "\n");
        String authorization = "WECHATPAY2-SHA256-RSA2048 mchid=\"" + config.merchantId() + "\",nonce_str=\"" + nonce
                + "\",signature=\"" + signature + "\",timestamp=\"" + timestamp + "\",serial_no=\"" + config.merchantSerial() + "\"";
        var request = HttpRequest.newBuilder(URI.create("https://api.mch.weixin.qq.com" + path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", authorization).header("Accept", "application/json").header("Content-Type", "application/json")
                .header("Wechatpay-Serial", config.platformKeyId()).method(method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        verify(response.headers().firstValue("Wechatpay-Timestamp").orElse(""), response.headers().firstValue("Wechatpay-Nonce").orElse(""),
                response.headers().firstValue("Wechatpay-Serial").orElse(""), response.headers().firstValue("Wechatpay-Signature").orElse(""), response.body());
        if (response.statusCode() < 200 || response.statusCode() >= 300) throw new BusinessException(502, "PAYMENT_PROVIDER_ERROR", "微信支付服务返回异常，请稍后重试");
        return json.readTree(response.body());
    }

    public void verify(String timestamp, String nonce, String serial, String signature, String body) {
        try {
            if (!serial.equals(config.platformKeyId()) || Math.abs(System.currentTimeMillis() / 1000 - Long.parseLong(timestamp)) > 300) throw new GeneralSecurityException();
            PublicKey key = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(pem(config.platformKey())));
            Signature rsa = Signature.getInstance("SHA256withRSA"); rsa.initVerify(key);
            rsa.update((timestamp + "\n" + nonce + "\n" + body + "\n").getBytes(StandardCharsets.UTF_8));
            if (!rsa.verify(Base64.getDecoder().decode(signature))) throw new GeneralSecurityException();
        } catch (Exception e) { throw new BusinessException(401, "PAYMENT_SIGNATURE", "支付消息签名无效"); }
    }

    public JsonNode decrypt(String body) throws Exception {
        JsonNode envelope = json.readTree(body), resource = envelope.path("resource");
        if (!"TRANSACTION.SUCCESS".equals(envelope.path("event_type").asText())
                || !"AEAD_AES_256_GCM".equals(resource.path("algorithm").asText())) throw new IllegalArgumentException("Unsupported event");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(config.apiV3Key().getBytes(StandardCharsets.UTF_8), "AES"),
                new GCMParameterSpec(128, resource.path("nonce").asText().getBytes(StandardCharsets.UTF_8)));
        cipher.updateAAD(resource.path("associated_data").asText().getBytes(StandardCharsets.UTF_8));
        return json.readTree(cipher.doFinal(Base64.getDecoder().decode(resource.path("ciphertext").asText())));
    }
    private String sign(String data) throws Exception {
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pem(config.merchantKey())));
        Signature rsa = Signature.getInstance("SHA256withRSA"); rsa.initSign(key); rsa.update(data.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(rsa.sign());
    }
    private byte[] pem(String path) throws Exception {
        String text = Files.readString(Path.of(path)).replaceAll("-----[^-]+-----", "").replaceAll("\\s", "");
        return Base64.getDecoder().decode(text);
    }
    private String qr(String url) throws Exception {
        var matrix = new QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 360, 360);
        BufferedImage image = new BufferedImage(360, 360, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < 360; x++) for (int y = 0; y < 360; y++) image.setRGB(x, y, matrix.get(x, y) ? 0 : 0xffffff);
        ByteArrayOutputStream out = new ByteArrayOutputStream(); ImageIO.write(image, "png", out); image.flush();
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
    }
}
