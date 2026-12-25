package com.ssafy.b108.walletslot.backend.infrastructure.sms;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AligoSmsSenderTest {

    @Test
    @DisplayName("제한 시간이 있는 공용 RestTemplate으로 보낸다")
    void usesSharedRestTemplate() {
        List<String> urls = new ArrayList<>();
        // 실제 문자 서버로 나가지 않도록 중간에서 응답한다
        RestTemplate shared = new RestTemplate();
        shared.getInterceptors().add((request, body, execution) -> {
            urls.add(request.getURI().toString());
            return new MockClientHttpResponse(new byte[0], HttpStatus.OK);
        });

        new ApplicationContextRunner()
                .withBean("restTemplate", RestTemplate.class, () -> shared)
                .withUserConfiguration(AligoSmsSender.class)
                .withPropertyValues("app.sms.provider=aligo", "app.sms.aligo.key=test",
                        "app.sms.aligo.userId=test", "app.sms.aligo.sender=test")
                .run(context -> assertThat(context.getBean(SmsSender.class).sendText("0000", "테스트")).isTrue());

        assertThat(urls).hasSize(1);
    }
}
