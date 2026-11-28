package com.productvisual;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.productvisual.account.AccountService;
import com.productvisual.ai.AiGateway;
import com.productvisual.common.BusinessException;
import com.productvisual.job.JobService;
import com.productvisual.payment.PaymentService;
import com.productvisual.security.TransferTokens;
import com.productvisual.workflow.ArtifactStore;
import com.productvisual.workflow.StrategyCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.ZipInputStream;
import java.io.ByteArrayInputStream;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BusinessIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate db;
    @Autowired JobService jobs;
    @Autowired AccountService accounts;
    @Autowired PaymentService payments;
    @Autowired ObjectMapper json;
    @Autowired ArtifactStore files;
    @Autowired StrategyCatalog catalog;
    @Autowired TransferTokens tokens;
    @Autowired TransactionTemplate tx;
    @MockitoSpyBean AiGateway ai;

    private long user() { return accounts.login("test-" + UUID.randomUUID()); }
    private MockHttpSession session(long id) { var session = new MockHttpSession(); session.setAttribute("uid",id); return session; }
    private byte[] image() throws Exception {
        var image = new BufferedImage(100,150,BufferedImage.TYPE_INT_RGB); var g=image.createGraphics();
        g.setColor(Color.WHITE);g.fillRect(0,0,100,150);g.setColor(Color.ORANGE);g.fillOval(20,30,60,90);g.dispose();
        var bytes=new ByteArrayOutputStream();ImageIO.write(image,"png",bytes);return bytes.toByteArray();
    }
    private String credit(long user, int uses, int cents) {
        String id="LB"+UUID.randomUUID().toString().replace("-","");
        db.update("INSERT INTO pv_order(order_id,user_id,request_id,package_id,package_name,credits,total_fee,payment_mode) VALUES(?,?,?,?,?,?,?,?)",id,user,UUID.randomUUID().toString(),"test","测试套餐",uses,cents,"native");
        payments.settle(notification(user,id,cents));return id;
    }
    private ObjectNode notification(long user,String order,int cents) {
        ObjectNode data=json.createObjectNode(); data.put("trade_state","SUCCESS");data.put("mchid","test-merchant");data.put("appid","test-app");
        data.put("out_trade_no",order);data.put("transaction_id","wx-"+order);
        data.putObject("amount").put("total",cents).put("currency","CNY");
        data.putObject("payer").put("openid",accounts.user(user).get("openid").toString());return data;
    }

    @Test void offlineWorkflowProducesSixImagesAndZipAndChargesOnce() throws Exception {
        long user=user();credit(user,1,600);var session=session(user);
        var upload=new MockMultipartFile("image","unsafe-name.jpg","image/jpeg",image());
        String response=mvc.perform(multipart("/api/jobs").file(upload).header("Idempotency-Key","workflow-test-01").session(session))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString();
        String id=json.readTree(response).path("job_id").asText();
        await().atMost(Duration.ofSeconds(40)).untilAsserted(()->assertThat(jobs.require(user,id).get("status")).isEqualTo("completed"));
        mvc.perform(get("/api/jobs/"+id).session(session)).andExpect(jsonPath("$.images.length()").value(6)).andExpect(jsonPath("$.progress").value(100));
        byte[] zip=mvc.perform(get("/api/jobs/"+id+"/download").session(session)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        List<String> names=new ArrayList<>();try(var stream=new ZipInputStream(new ByteArrayInputStream(zip))){java.util.zip.ZipEntry entry;while((entry=stream.getNextEntry())!=null){names.add(entry.getName());assertThat(ImageIO.read(stream)).isNotNull();}}
        assertThat(names).containsExactly("panel-01.png","panel-02.png","panel-03.png","panel-04.png","panel-05.png","product-long.png");
        assertThat(((Number) accounts.user(user).get("balance_cent")).longValue()).isZero();
        assertThat(jobs.create(user,"workflow-test-01",image()).get("job_id")).isEqualTo(id);
        String token=tokens.issue(user,id);
        mvc.perform(get("/api/download-transfer/"+token)).andExpect(status().isOk());
        mvc.perform(get("/api/jobs/"+id).session(session(user()))).andExpect(status().isNotFound());
        mvc.perform(get("/api/jobs/"+id+"/events").session(session)).andExpect(request().asyncStarted());
        mvc.perform(get("/api/account").session(session)).andExpect(jsonPath("$.consumption_records[0].amount_cent").value(600));
    }
    @Test void authenticationCsrfAndAdminRoleAreEnforced() throws Exception {
        mvc.perform(get("/api/account")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/wechat/dev-login").param("openid","alice").header("Origin","https://attacker.example")).andExpect(status().isForbidden());
        mvc.perform(get("/admin/api/users").session(session(user()))).andExpect(status().isUnauthorized());
        var admin=new MockHttpSession();
        mvc.perform(post("/admin/api/login").param("username","admin").param("password","dev-admin-change-me").session(admin)).andExpect(status().isOk());
        mvc.perform(get("/admin/api/users").session(admin)).andExpect(status().isOk()).andExpect(jsonPath("$.items").isArray());
        mvc.perform(get("/admin/api/users?page_size=101").session(admin)).andExpect(status().isBadRequest());
        String body="{\"package_id\":\"trial_1\",\"payment_mode\":\"native\",\"authorization\":\"forged\"}";
        mvc.perform(post("/api/payment/orders").contentType("application/json").content(body).header("X-Payment-Request-Id","security-test-1"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/payment/orders").session(session(user())).contentType("application/json").content(body).header("X-Payment-Request-Id","security-test-2"))
                .andExpect(status().isForbidden());
    }
    @Test void duplicateCallbacksCreditOnlyOnceAndRejectMismatches() {
        long user=user();String id=credit(user,5,2900);
        for(int n=0;n<3;n++)payments.settle(notification(user,id,2900));
        assertThat(((Number)accounts.user(user).get("credits")).intValue()).isEqualTo(5);
        assertThatThrownBy(()->payments.settle(notification(user,id,2901))).hasMessageContaining("金额");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM pv_credit_lot WHERE order_id=?",Integer.class,id)).isEqualTo(1);
    }
    @Test void concurrentReservationCannotOverspend() throws Exception {
        long user=user();credit(user,1,600);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Boolean>> calls=new ArrayList<>();
            for(int n=0;n<12;n++)calls.add(()->{try{tx.executeWithoutResult(s->{accounts.lock(user);accounts.reserve(user);});return true;}catch(Exception e){return false;}});
            int successful=0;for(var result:pool.invokeAll(calls))if(result.get())successful++;
            assertThat(successful).isEqualTo(1);
        }
    }
    @Test void lotRoundingConservesAllCentsAndSettlementIsIdempotent() {
        long user=user();credit(user,3,1000);List<Long> debits=new ArrayList<>();
        for(int n=0;n<3;n++) {
            String id=UUID.randomUUID().toString().replace("-","");
            tx.executeWithoutResult(s->{accounts.lock(user);accounts.reserve(user);db.update("INSERT INTO pv_job(id,user_id,request_id,input_hash,status,worker_id) VALUES(?,?,?,'hash','running','test-lease')",id,user,id);});
            accounts.complete(user,id,"test-lease");
            assertThatThrownBy(()->accounts.complete(user,id,"test-lease")).hasMessageContaining("执行权");
            debits.add(db.queryForObject("SELECT amount_cent FROM pv_job WHERE id=?",Long.class,id));
        }
        assertThat(debits).containsExactly(333L,333L,334L);
        assertThat(((Number)accounts.user(user).get("balance_cent")).longValue()).isZero();
    }
    @Test void failureReleasesReservationAndResumeReusesSameJob() throws Exception {
        long user=user();credit(user,1,600);
        String id=UUID.randomUUID().toString().replace("-","");
        files.write(files.directory(user,id).resolve("input.png"),image());
        tx.executeWithoutResult(s->{accounts.lock(user);accounts.reserve(user);db.update("INSERT INTO pv_job(id,user_id,request_id,input_hash,status,worker_id) VALUES(?,?,?,'hash','running','old-lease')",id,user,id);});
        jobs.fail(user,id,"old-lease","transient error");jobs.fail(user,id,"old-lease","transient error");
        assertThat(((Number)accounts.user(user).get("reserved")).intValue()).isZero();
        assertThat(jobs.resume(user,id).get("job_id")).isEqualTo(id);
        assertThat(((Number)accounts.user(user).get("reserved")).intValue()).isEqualTo(1);
        await().atMost(Duration.ofSeconds(25)).untilAsserted(()->assertThat(jobs.require(user,id).get("status")).isEqualTo("completed"));
    }
    @Test void staleWorkerCannotPublishOrSettle() throws Exception {
        long user=user();String id=UUID.randomUUID().toString().replace("-","");
        db.update("INSERT INTO pv_job(id,user_id,request_id,input_hash,status,worker_id) VALUES(?,?,?,'hash','running','new-lease')",id,user,id);
        var stage=files.directory(user,id).resolve("stage.png");files.write(stage,image());
        assertThatThrownBy(()->jobs.publish(user,id,"old-lease",stage,"panel-01.png")).hasMessageContaining("执行权");
        assertThatThrownBy(()->accounts.complete(user,id,"old-lease")).hasMessageContaining("执行权");
        assertThat(Files.exists(stage.resolveSibling("panel-01.png"))).isFalse();
        jobs.fail(user,id,"new-lease","test cleanup");
    }
    @Test void invalidImagesUnsupportedCategoryAndTamperedTokensAreRejected() throws Exception {
        assertThatThrownBy(()->files.sanitize(new byte[]{1,2,3})).hasMessageContaining("图片");
        assertThatThrownBy(()->catalog.strategy("apparel")).hasMessageContaining("服装");
        assertThatThrownBy(()->tokens.verify(tokens.issue(123,"a".repeat(32))+"x")).hasMessageContaining("过期");
        mvc.perform(multipart("/api/jobs").file(new MockMultipartFile("image","x.png","image/png",image())).session(session(user())))
                .andExpect(status().isBadRequest());
    }
    @Test void interruptedGenerationResumesOnlyTheMissingPanel() throws Exception {
        long user=user();credit(user,1,600);
        var failOnce=new java.util.concurrent.atomic.AtomicBoolean(true);
        Map<Integer,java.util.concurrent.atomic.AtomicInteger> calls=new ConcurrentHashMap<>();
        org.mockito.Mockito.doAnswer(invocation->{
            int panel=invocation.getArgument(2);
            calls.computeIfAbsent(panel,k->new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
            if(panel==2&&failOnce.compareAndSet(true,false))throw new BusinessException(502,"TEST_TRANSIENT","test failure");
            return invocation.callRealMethod();
        }).when(ai).generate(org.mockito.ArgumentMatchers.<java.util.List<java.nio.file.Path>>any(),org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyInt(),org.mockito.ArgumentMatchers.any());
        String id=jobs.create(user,"checkpoint-recovery-test",image()).get("job_id").toString();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(()->assertThat(jobs.require(user,id).get("status")).isEqualTo("failed"));
        assertThat(((Number)accounts.user(user).get("reserved")).intValue()).isZero();
        for(int n:List.of(1,3,4,5))assertThat(files.valid(files.directory(user,id).resolve(ArtifactStore.panel(n)))).isTrue();
        jobs.resume(user,id);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(()->assertThat(jobs.require(user,id).get("status")).isEqualTo("completed"));
        for(int n=1;n<=5;n++)assertThat(calls.get(n).get()).isEqualTo(n==2?2:1);
        assertThat(((Number)accounts.user(user).get("credits")).intValue()).isZero();
    }
    @Test void legacyImportPreservesBalancesDatesAndCompletedImagesAndIsRepeatable(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temporary) throws Exception {
        String openid="legacy-"+UUID.randomUUID();String order="LB"+UUID.randomUUID().toString().replace("-","");
        String id=UUID.randomUUID().toString().replace("-","");String url="jdbc:sqlite:"+temporary.resolve("legacy.db");
        try(var connection=java.sql.DriverManager.getConnection(url);var statement=connection.createStatement()){
            statement.execute("CREATE TABLE users(id INTEGER,openid TEXT,status TEXT,created_at TEXT,updated_at TEXT)");
            statement.execute("CREATE TABLE wx_user(openid TEXT,balance_cent INTEGER,use_credits INTEGER)");
            statement.execute("CREATE TABLE credit_lot(order_id TEXT,openid TEXT,remaining_uses INTEGER,remaining_amount_cent INTEGER,created_at TEXT)");
            statement.execute("CREATE TABLE pay_order(order_id TEXT,openid TEXT,total_fee INTEGER,package_id TEXT,package_name TEXT,credits INTEGER,pay_status INTEGER,transaction_id TEXT,payment_mode TEXT,create_time TEXT,pay_time TEXT)");
            statement.execute("CREATE TABLE generation_charge(job_id TEXT,openid TEXT,status TEXT,amount_cent INTEGER)");
            try(var insert=connection.prepareStatement("INSERT INTO users VALUES(1,?,'active','2025-01-01T00:00:00+00:00','2025-01-02T00:00:00+00:00')")){insert.setString(1,openid);insert.executeUpdate();}
            try(var insert=connection.prepareStatement("INSERT INTO wx_user VALUES(?,1000,2)")){insert.setString(1,openid);insert.executeUpdate();}
            try(var insert=connection.prepareStatement("INSERT INTO credit_lot VALUES(?,?,2,1000,'2025-01-01T00:00:00+00:00')")){insert.setString(1,order);insert.setString(2,openid);insert.executeUpdate();}
            try(var insert=connection.prepareStatement("INSERT INTO pay_order VALUES(?,?,1600,'legacy','历史套餐',3,1,?,'native','2025-01-01T00:00:00+00:00','2025-01-01T00:00:00+00:00')")){insert.setString(1,order);insert.setString(2,openid);insert.setString(3,"wx-"+order);insert.executeUpdate();}
            try(var insert=connection.prepareStatement("INSERT INTO generation_charge VALUES(?,?,'completed',600)")){insert.setString(1,id);insert.setString(2,openid);insert.executeUpdate();}
        }
        var legacyRoot=temporary.resolve("outputs");var oldDir=legacyRoot.resolve("wechat-1-test/job-test");Files.createDirectories(oldDir);
        Files.write(oldDir.resolve("input.jpg"),image());for(int n=1;n<=5;n++)Files.write(oldDir.resolve(ArtifactStore.panel(n)),image());
        Files.write(oldDir.resolve("jewelry-long.png"),image());
        files.writeJson(oldDir.resolve("job-state.json"),Map.of("job_id",id,"user_id",1,"status","completed","input_name","input.jpg","created_at","2025-01-02T00:00:00+00:00","updated_at","2025-01-02T00:00:00+00:00"));
        String before=ArtifactStore.hash(Files.readAllBytes(temporary.resolve("legacy.db")));
        var importer=new com.productvisual.config.LegacyImporter(db,tx,files,json);
        org.springframework.test.util.ReflectionTestUtils.setField(importer,"url",url);
        org.springframework.test.util.ReflectionTestUtils.setField(importer,"username","");
        org.springframework.test.util.ReflectionTestUtils.setField(importer,"password","");
        org.springframework.test.util.ReflectionTestUtils.setField(importer,"legacyOutputs",legacyRoot.toString());
        importer.run(new org.springframework.boot.DefaultApplicationArguments(new String[0]));
        importer.run(new org.springframework.boot.DefaultApplicationArguments(new String[0]));
        long user=db.queryForObject("SELECT id FROM pv_user WHERE openid=?",Long.class,openid);
        assertThat(((Number)accounts.user(user).get("credits")).intValue()).isEqualTo(2);
        assertThat(jobs.require(user,id).get("status")).isEqualTo("completed");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM pv_order WHERE order_id=?",Integer.class,order)).isEqualTo(1);
        assertThat(Files.exists(files.directory(user,id).resolve("product-images.zip"))).isTrue();
        assertThat(db.queryForObject("SELECT created_at FROM pv_user WHERE id=?",java.sql.Timestamp.class,user).toInstant()).isEqualTo(java.time.Instant.parse("2025-01-01T00:00:00Z"));
        assertThat(ArtifactStore.hash(Files.readAllBytes(temporary.resolve("legacy.db")))) .isEqualTo(before);
    }
}
