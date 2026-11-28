package com.productvisual.config;

import com.productvisual.account.AccountService;
import com.productvisual.job.JobService;
import com.productvisual.workflow.ArtifactStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

@Component
@ConditionalOnProperty("app.cli-input")
public class CliRunner implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(CliRunner.class);
    private final AccountService accounts;
    private final JobService jobs;
    private final ArtifactStore files;
    private final AppProperties config;
    private final ConfigurableApplicationContext context;
    @Value("${app.cli-input}") private String input;
    @Value("${app.cli-user:cli-local}") private String openid;
    @Value("${app.cli-detail:}") private String detail;
    @Value("${app.cli-style:}") private String style;
    public CliRunner(AccountService accounts, JobService jobs, ArtifactStore files, AppProperties config, ConfigurableApplicationContext context) {
        this.accounts=accounts; this.jobs=jobs; this.files=files; this.config=config; this.context=context;
    }
    @Override public void run(ApplicationArguments arguments) throws Exception {
        if (!config.development()) throw new IllegalStateException("CLI 仅限本地受信任环境，生产通过鉴权 API 提交任务");
        long user = accounts.login(openid);
        String id = jobs.create(user, UUID.randomUUID().toString(), () -> Files.readAllBytes(Path.of(input)),
                detail.isBlank() ? null : () -> Files.readAllBytes(Path.of(detail)), style.isBlank() ? null : () -> Files.readAllBytes(Path.of(style))).get("job_id").toString();
        long deadline = System.currentTimeMillis() + (config.jobTimeoutSeconds()+30L)*1000;
        while (System.currentTimeMillis() < deadline) {
            var job = jobs.require(user, id);
            if ("completed".equals(job.get("status"))) { LOG.info("CLI output={}", files.directory(user,id)); context.close(); return; }
            if ("failed".equals(job.get("status"))) throw new IllegalStateException("CLI failed: " + job.get("error"));
            Thread.sleep(500);
        }
        throw new IllegalStateException("CLI timed out");
    }
}
