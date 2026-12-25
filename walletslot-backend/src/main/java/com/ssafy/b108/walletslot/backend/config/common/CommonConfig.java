package com.ssafy.b108.walletslot.backend.config.common;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.time.Duration;
import java.util.Base64;

@Configuration
public class CommonConfig {

    /**
     * 기본 RestTemplate은 응답을 무기한 기다린다. 읽기 제한은 거래 동기화의 금융망 제한(10초)과 맞춘다.
     */
    @Bean
    public RestTemplate restTemplate(
            @Value("${rest-template.connect-timeout:3s}") Duration connectTimeout,
            @Value("${rest-template.read-timeout:10s}") Duration readTimeout
    ) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(connectTimeout);
        requestFactory.setReadTimeout(readTimeout);
        return new RestTemplate(requestFactory);
    }

    @Value("${encryption.aes.base64-key}")
    private String base64Key;

    @Bean
    public SecretKey encryptionKey() {
        byte[] decodedKey = Base64.getDecoder().decode(base64Key);
        return new SecretKeySpec(decodedKey, 0, decodedKey.length, "AES");
    }
}
