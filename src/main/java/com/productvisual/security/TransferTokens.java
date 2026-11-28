package com.productvisual.security;

import com.productvisual.common.BusinessException;
import com.productvisual.config.AppProperties;
import org.springframework.stereotype.Component;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.UUID;

@Component
public class TransferTokens {
    private final byte[] secret;
    public TransferTokens(AppProperties config) {
        secret = (config.transferSecret().isBlank() ? UUID.randomUUID().toString() : config.transferSecret()).getBytes(StandardCharsets.UTF_8);
    }
    public String issue(long user, String job) {
        String payload = user + ":" + job + ":" + (System.currentTimeMillis() / 1000 + 600);
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return encoded + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sign(encoded));
    }
    public String[] verify(String token) {
        try {
            String[] pieces = token.split("\\.");
            if (pieces.length != 2 || !MessageDigest.isEqual(sign(pieces[0]), Base64.getUrlDecoder().decode(pieces[1]))) throw new IllegalArgumentException();
            String[] data = new String(Base64.getUrlDecoder().decode(pieces[0]), StandardCharsets.UTF_8).split(":");
            if (data.length != 3 || Long.parseLong(data[2]) < System.currentTimeMillis() / 1000) throw new IllegalArgumentException();
            return data;
        } catch (RuntimeException e) { throw new BusinessException(403, "INVALID_TRANSFER", "下载链接无效或已过期"); }
    }
    private byte[] sign(String payload) {
        try { Mac mac = Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(secret, "HmacSHA256")); return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
