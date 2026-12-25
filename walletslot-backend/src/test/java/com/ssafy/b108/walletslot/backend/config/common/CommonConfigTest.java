package com.ssafy.b108.walletslot.backend.config.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class CommonConfigTest {

    @Test
    @DisplayName("연결은 되지만 답하지 않는 서버를 제한 시간까지만 기다린다")
    void readTimeout() {
        new ApplicationContextRunner()
                .withInitializer(context -> context.getBeanFactory()
                        .setConversionService(ApplicationConversionService.getSharedInstance()))
                .withUserConfiguration(CommonConfig.class)
                .withPropertyValues(
                        "encryption.aes.base64-key=" + Base64.getEncoder().encodeToString(new byte[16]),
                        "rest-template.read-timeout=300ms")
                .run(context -> {
                    RestTemplate restTemplate = context.getBean(RestTemplate.class);
                    // accept하지 않아도 연결은 대기열에서 맺어지고, 응답은 오지 않는다
                    try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                        String url = "http://127.0.0.1:" + silent.getLocalPort() + "/";
                        assertTimeoutPreemptively(Duration.ofSeconds(3), () ->
                                assertThatThrownBy(() -> restTemplate.getForObject(url, String.class))
                                        .isInstanceOf(ResourceAccessException.class));
                    }
                });
    }
}
