package com.productvisual.config;

import jakarta.annotation.PostConstruct;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("app")
public record AppProperties(boolean development, boolean mockAi, boolean paymentRequired,
        String outputRoot, String publicUrl, String adminUsername, String adminPasswordHash,
        String transferSecret, @Min(1) int workers, @Min(1) int queueCapacity, @Min(1) int perUserLimit,
        @Min(10) int jobTimeoutSeconds, @Min(1) int aiParallelism, @Min(1) int aiAttempts,
        @Min(1) int semanticAttempts, @Min(1) int aiTimeoutSeconds, String visionUrl, String visionKey,
        String visionModel, String imageUrl, String imageKey, String imageModel,
        String wechatAppId, String wechatSecret, String merchantId, String merchantSerial,
        String merchantKey, String platformKey, String platformKeyId, String apiV3Key) {
    @PostConstruct
    void validateProduction() {
        if (!development && (mockAi || !publicUrl.startsWith("https://")
                || !adminPasswordHash.matches("\\$2[aby]\\$[0-9]{2}\\$[./A-Za-z0-9]{53}") || transferSecret.length() < 32
                || visionKey.isBlank() || imageKey.isBlank()
                || wechatAppId.isBlank() || wechatSecret.isBlank())) {
            throw new IllegalStateException("生产环境必须配置 HTTPS、真实 AI、微信登录、管理员 BCrypt 密码和至少32字符下载签名密钥");
        }
        if (!development && paymentRequired && (merchantId.isBlank() || merchantSerial.isBlank()
                || platformKeyId.isBlank() || apiV3Key.getBytes(java.nio.charset.StandardCharsets.UTF_8).length != 32)) {
            throw new IllegalStateException("生产计费必须配置完整微信支付参数");
        }
    }
}
