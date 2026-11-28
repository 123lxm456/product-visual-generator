package com.productvisual;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.productvisual.ai.AiGateway;
import com.productvisual.config.AppProperties;
import com.productvisual.workflow.ArtifactStore;
import com.productvisual.workflow.StrategyCatalog;
import com.sun.net.httpserver.HttpServer;
import jakarta.validation.Validation;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

class AiProtocolTest {
    @TempDir Path root;
    HttpServer server;
    ExecutorService serverExecutor;
    AiGateway gateway;
    ArtifactStore files;
    ObjectMapper json;
    AtomicInteger calls=new AtomicInteger(),active=new AtomicInteger(),maxActive=new AtomicInteger();
    volatile int transientResponses;
    volatile int permanentStatus;
    volatile String observedRequest;
    String encoded;
    volatile String chatAnswer;

    @BeforeEach void setup() throws Exception {
        json=new ObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        serverExecutor=Executors.newVirtualThreadPerTaskExecutor();server.setExecutor(serverExecutor);
        server.createContext("/v1/images/edits",exchange->{
            int n=calls.incrementAndGet(),current=active.incrementAndGet();maxActive.accumulateAndGet(current,Math::max);
            try {
                observedRequest=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
                Thread.sleep(100);
                int status=permanentStatus!=0?permanentStatus:(n<=transientResponses?429:200);
                if(status==429)exchange.getResponseHeaders().set("Retry-After","0");
                byte[] response=(status==200?"{\"data\":[{\"b64_json\":\""+encoded+"\"}]}":"{\"error\":\"sensitive provider failure\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status,response.length);exchange.getResponseBody().write(response);
            } catch(InterruptedException e){Thread.currentThread().interrupt();}
            finally{active.decrementAndGet();exchange.close();}
        });
        server.start();
        String base="http://127.0.0.1:"+server.getAddress().getPort()+"/v1";
        AppProperties config=new AppProperties(true,false,false,root.toString(),"http://localhost","admin","","",
                2,100,5,60,2,3,2,3,base,"test-key","test-vision",base,"test-key","test-image",
                "","","","","","","","");
        files=new ArtifactStore(config,json);
        var validator=Validation.buildDefaultValidatorFactory().getValidator();
        gateway=new AiGateway(config,json,validator,files,new StrategyCatalog(json));
        encoded=Base64.getEncoder().encodeToString(image());
        Map<String,Object> analysis=new LinkedHashMap<>();
        analysis.put("category","bags");analysis.put("subcategory","手提包");analysis.put("name","测试商品");analysis.put("item_count",1);
        analysis.put("description","visible bag topology");analysis.put("materials",List.of("visible material"));analysis.put("details",List.of("visible handle"));
        analysis.put("preserve",List.of("handle connections"));analysis.put("excluded_context",List.of());analysis.put("visibility_limits",List.of());
        analysis.put("copy",java.util.stream.IntStream.range(0,5).mapToObj(n->Map.of("title","商品展示","body","观察商品细节\n保留真实结构")).toList());
        chatAnswer=json.writeValueAsString(analysis);
        server.createContext("/v1/chat/completions",exchange->{
            exchange.getRequestBody().readAllBytes();
            byte[] response=json.writeValueAsBytes(Map.of("choices",List.of(Map.of("message",Map.of("content",chatAnswer)))));
            exchange.sendResponseHeaders(200,response.length);exchange.getResponseBody().write(response);exchange.close();
        });
    }
    @AfterEach void teardown(){server.stop(0);serverExecutor.shutdownNow();}
    byte[] image() throws Exception {
        var image=new BufferedImage(40,60,BufferedImage.TYPE_INT_RGB);var g=image.createGraphics();g.setColor(Color.CYAN);g.fillRect(0,0,40,60);g.dispose();
        var out=new ByteArrayOutputStream();ImageIO.write(image,"png",out);return out.toByteArray();
    }
    @Test void multipartEditRetriesRateLimitThenValidatesDecodedImage() throws Exception {
        transientResponses=1;Path input=root.resolve("input.png");Files.write(input,image());
        Path output=root.resolve("panel.png");gateway.generate(input,"preserve exact product",1,output);
        assertThat(calls.get()).isEqualTo(2);assertThat(files.valid(output)).isTrue();
        assertThat(observedRequest).contains("name=\"image\"; filename=\"input.png\"","preserve exact product","test-image");
    }
    @Test void permanentErrorsAreNotRetriedOrLeaked() throws Exception {
        permanentStatus=400;Path input=root.resolve("input.png");Files.write(input,image());
        assertThatThrownBy(()->gateway.generate(input,"prompt",1,root.resolve("out.png"))).hasMessageContaining("拒绝").hasMessageNotContaining("sensitive");
        assertThat(calls.get()).isEqualTo(1);
    }
    @Test void sharedSemaphoreBoundsConcurrentProviderCalls() throws Exception {
        Path input=root.resolve("input.png");Files.write(input,image());
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
            List<Callable<Void>> tasks=new ArrayList<>();
            for(int n=1;n<=6;n++){int panel=n;tasks.add(()->{gateway.generate(input,"prompt",panel,root.resolve("out-"+panel+".png"));return null;});}
            for(var future:pool.invokeAll(tasks))future.get();
        }
        assertThat(maxActive.get()).isLessThanOrEqualTo(2);assertThat(calls.get()).isEqualTo(6);
    }
    @Test void invalidProviderImageIsNotPublished() throws Exception {
        encoded=Base64.getEncoder().encodeToString("not an image".getBytes(StandardCharsets.UTF_8));
        Path input=root.resolve("input.png");Files.write(input,image());Path output=root.resolve("out.png");
        assertThatThrownBy(()->gateway.generate(input,"prompt",1,output)).hasMessageContaining("图片");
        assertThat(Files.exists(output)).isFalse();
    }
    @Test void visionProtocolValidatesStructuredAnalysisAndQualityVerdict() throws Exception {
        Path input=root.resolve("input.png");Files.write(input,image());var spec=gateway.analyze(input);
        assertThat(spec.category()).isEqualTo("bags");assertThat(spec.copy()).hasSize(5);
        List<Map<String,Object>> verdict=new ArrayList<>();
        for(int n=1;n<=5;n++){
            var image=new BufferedImage(40,60,BufferedImage.TYPE_INT_RGB);var g=image.createGraphics();int shade=(n-1)*50;
            g.setColor(new Color(shade,shade,shade));g.fillRect(0,0,40,60);g.dispose();files.writeImage(root.resolve(ArtifactStore.panel(n)),image);
            verdict.add(Map.of("number",n,"fidelity",n==3?.7:1.,"composition",1.,"identity_exact",n!=3,"physically_valid",true,"mirror_consistent",true));
        }
        chatAnswer=json.writeValueAsString(Map.of("panels",verdict));
        assertThat(gateway.assess(input,root,spec)).containsExactly(3);
        chatAnswer="{\"panels\":[]}";
        assertThatThrownBy(()->gateway.assess(input,root,spec)).hasMessageContaining("Incomplete");
    }
    @Test void malformedAnalysisFailsClosed() throws Exception {
        Path input=root.resolve("input.png");Files.write(input,image());chatAnswer="{\"category\":\"bags\"}";
        assertThatThrownBy(()->gateway.analyze(input)).hasMessageContaining("不符合业务约束");
    }
}
