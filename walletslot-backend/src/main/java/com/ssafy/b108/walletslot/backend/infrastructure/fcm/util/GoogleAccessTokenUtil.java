package com.ssafy.b108.walletslot.backend.infrastructure.fcm.util;

import com.google.auth.oauth2.GoogleCredentials;
import com.ssafy.b108.walletslot.backend.global.error.AppException;
import com.ssafy.b108.walletslot.backend.global.error.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;

@Slf4j
@Component
public class GoogleAccessTokenUtil {

    // Field
    @Value("${fcm.server.service-account-json-path}")
    private String SERVICE_ACCOUNT_PATH;

    private GoogleCredentials googleCredentials;

    // Method
    /**
     * 토큰을 만료가 임박할 때까지 재사용한다. 만료 여유 시간과 동시 갱신 처리는 GoogleCredentials가 맡으므로
     * 인스턴스를 하나만 두면 여러 스레드가 함께 불러도 발급은 한 번만 일어난다.
     */
    public String getAccessToken() {
        try {
            GoogleCredentials credentials = credentials();
            credentials.refreshIfExpired();
            return credentials.getAccessToken().getTokenValue();
        } catch (Exception e) {
            log.error("[GoogleAccessTokenUtil] 액세스 토큰 발급 실패", e);
            throw new AppException(ErrorCode.INTERNAL_SERVER_ERROR, "GoogleAccessTokenUtil - 001");
        }
    }

    private synchronized GoogleCredentials credentials() throws IOException {
        if (googleCredentials == null) {
            try (InputStream serviceAccount = new ClassPathResource(SERVICE_ACCOUNT_PATH).getInputStream()) {
                googleCredentials = GoogleCredentials.fromStream(serviceAccount)
                        .createScoped(Collections.singletonList("https://www.googleapis.com/auth/firebase.messaging"));
            }
        }
        return googleCredentials;
    }
}
