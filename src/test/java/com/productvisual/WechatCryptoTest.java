package com.productvisual;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.productvisual.config.AppProperties;
import com.productvisual.payment.WechatPayClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class WechatCryptoTest {
    @TempDir Path root;
    @Test void verifiesRsaAndDecryptsAuthenticatedCallbackRejectingTampering() throws Exception {
        var keys=KeyPairGenerator.getInstance("RSA");keys.initialize(2048);var pair=keys.generateKeyPair();
        Path publicKey=root.resolve("platform.pem");
        Files.writeString(publicKey,"-----BEGIN PUBLIC KEY-----\n"+Base64.getMimeEncoder(64,new byte[]{'\n'}).encodeToString(pair.getPublic().getEncoded())+"\n-----END PUBLIC KEY-----");
        String aes="0123456789abcdef0123456789abcdef",nonce="123456789012",aad="transaction";
        var config=new AppProperties(true,true,false,root.toString(),"http://localhost","admin","","",1,100,5,60,2,3,2,3,
                "http://localhost","","vision","http://localhost","","image","test-app","","merchant","", "",publicKey.toString(),"PUB_KEY_ID_TEST",aes);
        ObjectMapper json=new ObjectMapper();var client=new WechatPayClient(config,json);
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(aes.getBytes(StandardCharsets.UTF_8),"AES"),new GCMParameterSpec(128,nonce.getBytes(StandardCharsets.UTF_8)));
        cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        String ciphertext=Base64.getEncoder().encodeToString(cipher.doFinal("{\"trade_state\":\"SUCCESS\"}".getBytes(StandardCharsets.UTF_8)));
        String body=json.writeValueAsString(Map.of("event_type","TRANSACTION.SUCCESS","resource",Map.of("algorithm","AEAD_AES_256_GCM","nonce",nonce,"associated_data",aad,"ciphertext",ciphertext)));
        String time=Long.toString(System.currentTimeMillis()/1000),requestNonce="nonce";
        Signature rsa=Signature.getInstance("SHA256withRSA");rsa.initSign(pair.getPrivate());
        rsa.update((time+"\n"+requestNonce+"\n"+body+"\n").getBytes(StandardCharsets.UTF_8));
        String signature=Base64.getEncoder().encodeToString(rsa.sign());
        client.verify(time,requestNonce,"PUB_KEY_ID_TEST",signature,body);
        assertThat(client.decrypt(body).path("trade_state").asText()).isEqualTo("SUCCESS");
        assertThatThrownBy(()->client.verify(time,requestNonce,"PUB_KEY_ID_TEST",signature,body+" ")).hasMessageContaining("签名");
        assertThatThrownBy(()->client.verify("1",requestNonce,"PUB_KEY_ID_TEST",signature,body)).hasMessageContaining("签名");
        String modified=body.replace("\"associated_data\":\"transaction\"","\"associated_data\":\"tampered\"");
        assertThatThrownBy(()->client.decrypt(modified)).isInstanceOf(GeneralSecurityException.class);
    }
}
