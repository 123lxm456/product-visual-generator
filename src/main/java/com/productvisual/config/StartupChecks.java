package com.productvisual.config;

import jakarta.annotation.PostConstruct;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class StartupChecks {
    private final AppProperties config;
    private final Environment environment;
    public StartupChecks(AppProperties config, Environment environment) { this.config=config;this.environment=environment; }
    @PostConstruct void verify() {
        if (environment.acceptsProfiles(org.springframework.core.env.Profiles.of("prod")) && config.development())
            throw new IllegalStateException("prod profile 禁止启用开发登录");
        if (!config.development() && (!environment.getProperty("spring.datasource.url", "").startsWith("jdbc:mysql:")
                || !environment.getProperty("server.servlet.session.cookie.secure", Boolean.class, false)))
            throw new IllegalStateException("生产环境要求 MySQL 数据库及 Secure 会话 Cookie，请使用 prod profile");
    }
}
