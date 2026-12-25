package com.ssafy.b108.walletslot.backend.config.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;

@Configuration
public class WebClientConfig {

    @Bean
    public WebClient ssafyGmsWebClient(@Value("${api.ssafy.gms.key}") String ssafyGmsKey) {
        return WebClient.builder()
                .baseUrl("https://gms.ssafy.io/gmsapi/api.openai.com/v1")
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + ssafyGmsKey)
                .build();
    }

    /**
     * 응답 크기 제한(기본 256KB)은 거래가 많은 계좌의 목록이 넘을 수 있어 RestTemplate처럼 두지 않는다.
     */
    @Bean
    public WebClient ssafyFinanceWebClient(@Value("${api.ssafy.finance.baseUrl:https://finopenapi.ssafy.io}") String baseUrl) {
        return WebClient.builder()
                .baseUrl(baseUrl)
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(-1))
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    @Bean
    public WebClient gptWebClient(@Value("${api.haeji.openai.key}") String openAiKey) {
        return WebClient.builder()
                .baseUrl("https://api.openai.com/v1")
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + openAiKey)
                .build();
    }

    @Bean
    public WebClient fcmWebClient(@Value("${fcm.server.project-id}") String projectId) {
        return WebClient.builder()
                .baseUrl("https://fcm.googleapis.com/v1/projects/" + projectId + "/messages:send")
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }
}
