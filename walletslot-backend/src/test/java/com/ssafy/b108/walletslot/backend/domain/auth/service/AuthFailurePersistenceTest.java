package com.ssafy.b108.walletslot.backend.domain.auth.service;

import com.ssafy.b108.walletslot.backend.config.security.JwtProvider;
import com.ssafy.b108.walletslot.backend.domain.auth.dto.Tokens;
import com.ssafy.b108.walletslot.backend.domain.auth.entity.PepperKey;
import com.ssafy.b108.walletslot.backend.domain.auth.entity.RefreshToken;
import com.ssafy.b108.walletslot.backend.domain.auth.entity.UserPin;
import com.ssafy.b108.walletslot.backend.domain.auth.repository.PepperKeyRepository;
import com.ssafy.b108.walletslot.backend.domain.auth.repository.RefreshTokenRepository;
import com.ssafy.b108.walletslot.backend.domain.auth.repository.UserPinRepository;
import com.ssafy.b108.walletslot.backend.domain.transaction.service.LockQueryTimeouts;
import com.ssafy.b108.walletslot.backend.domain.transaction.service.SqlProbe;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import com.ssafy.b108.walletslot.backend.domain.user.repository.UserRepository;
import com.ssafy.b108.walletslot.backend.global.crypto.PasswordUpgrader;
import com.ssafy.b108.walletslot.backend.global.crypto.PepperSecretProvider;
import com.ssafy.b108.walletslot.backend.global.error.AppException;
import com.ssafy.b108.walletslot.backend.global.error.ErrorCode;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** 인증에 실패해 예외를 던지더라도 실패 횟수와 토큰 폐기는 DB에 남아야 한다. */
@DataJpaTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=3000",
        "spring.jpa.properties.hibernate.session_factory.statement_inspector=com.ssafy.b108.walletslot.backend.domain.transaction.service.SqlProbe",
        "spring.jpa.hibernate.ddl-auto=create",
        "spring.jpa.show-sql=false",
        "app.security.refresh.enabled=true"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@Import({AuthService.class, RefreshTokenServiceDb.class, JwtProvider.class, LockQueryTimeouts.class})
class AuthFailurePersistenceTest {

    private static final String PHONE = "00000001";
    private static final String DEVICE = "device-1";
    private static final String PEPPER = "test-pepper";
    private static final String PIN = "123456";
    private static final String WRONG_PIN = "000000";
    private static final String NEW_PIN = "654321";

    @DynamicPropertySource
    static void jwtSecret(DynamicPropertyRegistry registry) {
        registry.add("app.security.jwt.secret_b64", () -> Base64.getEncoder().encodeToString(new byte[32]));
    }

    @Autowired AuthService authService;
    @Autowired RefreshTokenServiceDb refreshTokenService;
    @Autowired UserRepository userRepository;
    @Autowired UserPinRepository userPinRepository;
    @Autowired PepperKeyRepository pepperKeyRepository;
    @Autowired RefreshTokenRepository refreshTokenRepository;
    @Autowired JwtProvider jwtProvider;
    @Autowired JdbcTemplate jdbcTemplate;

    @MockitoBean PepperSecretProvider pepperSecrets;
    @MockitoBean PasswordUpgrader passwordUpgrader;
    @MockitoBean OtpService otpService;
    @MockitoBean PhoneVerifyTicketService phoneVerifyTicketService;

    private Long userId;

    @BeforeEach
    void prepareUser() {
        // 운영 DB가 기본값으로 채우는 컬럼들
        jdbcTemplate.execute("ALTER TABLE `user` ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbcTemplate.execute("ALTER TABLE pepper_keys ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP");
        jdbcTemplate.execute("ALTER TABLE pepper_keys ALTER COLUMN rotated_at SET DEFAULT CURRENT_TIMESTAMP");
        when(pepperSecrets.getSecret(any())).thenReturn(PEPPER);

        User user = userRepository.save(User.builder()
                .userKey("user-key").name("사용자").phoneNumber(PHONE).gender(User.Gender.FEMALE)
                .birthDate(LocalDateTime.of(2000, 1, 1, 0, 0)).baseDay((short) 1).build());
        userId = user.getId();
        PepperKey pepperKey = pepperKeyRepository.save(PepperKey.builder()
                .keyAlias("test").status(PepperKey.Status.ACTIVATE).build());
        userPinRepository.save(UserPin.builder()
                .user(user).pepperKey(pepperKey).cost(4)
                .bcryptedPin(new BCryptPasswordEncoder(4).encode(PEPPER + PIN)).build());
    }

    @Test
    @DisplayName("로그인에서 PIN을 다섯 번 틀리면 잠기고, 그 뒤에는 맞는 PIN도 거부한다")
    void loginLocksAfterFiveFailures() {
        for (int i = 0; i < 4; i++) {
            assertFails(ErrorCode.LOGIN_FAILED, () -> authService.login(PHONE, WRONG_PIN, DEVICE));
        }
        assertThat(userPin().getFailedCount()).isEqualTo(4);

        assertFails(ErrorCode.LOGIN_FAILED, () -> authService.login(PHONE, WRONG_PIN, DEVICE));
        assertFails(ErrorCode.PIN_LOCKED, () -> authService.login(PHONE, PIN, DEVICE));
    }

    @Test
    @DisplayName("Access만 발급하는 로그인도 실패 횟수를 센다")
    void accessOnlyLoginCountsFailure() {
        assertFails(ErrorCode.LOGIN_FAILED, () -> authService.loginForAccessOnly(PHONE, WRONG_PIN, DEVICE));

        assertThat(userPin().getFailedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("PIN 변경에서 현재 PIN을 틀려도 실패 횟수를 센다")
    void changePinCountsFailure() {
        assertFails(ErrorCode.PIN_MISMATCH, () -> authService.changePin(userId, WRONG_PIN, "654321"));

        assertThat(userPin().getFailedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("잠긴 뒤에는 현재 PIN이 맞아도 PIN을 바꿀 수 없다")
    void changePinIsRejectedWhileLocked() {
        for (int i = 0; i < 5; i++) {
            assertFails(ErrorCode.PIN_MISMATCH, () -> authService.changePin(userId, WRONG_PIN, "654321"));
        }

        assertFails(ErrorCode.PIN_LOCKED, () -> authService.changePin(userId, WRONG_PIN, "654321"));
        assertFails(ErrorCode.PIN_LOCKED, () -> authService.changePin(userId, PIN, "654321"));
    }

    @Test
    @DisplayName("동시에 틀려도 실패 횟수를 모두 센다")
    void concurrentFailuresAreAllCounted() throws Exception {
        SqlProbe.runTogether("update user_pin ", 1,
                () -> catchThrowable(() -> authService.login(PHONE, WRONG_PIN, DEVICE)),
                () -> catchThrowable(() -> authService.loginForAccessOnly(PHONE, WRONG_PIN, DEVICE)));
        assertThat(userPin().getFailedCount()).isEqualTo(2);

        SqlProbe.runTogether("update user_pin ", 1,
                () -> catchThrowable(() -> authService.changePin(userId, WRONG_PIN, "654321")),
                () -> catchThrowable(() -> authService.login(PHONE, WRONG_PIN, DEVICE)));
        assertThat(userPin().getFailedCount()).isEqualTo(4);
    }

    @Test
    @DisplayName("PIN을 재설정하는 동안 옛 PIN으로 로그인해도 새 PIN이 되돌아가지 않는다")
    void resetPinSurvivesConcurrentLogin() throws Exception {
        when(otpService.verify(any(), any(), any())).thenReturn(true);

        SqlProbe.runTogether("update user_pin ", 1,
                () -> catchThrowable(() -> authService.login(PHONE, WRONG_PIN, DEVICE)),
                () -> {
                    authService.resetPin(PHONE, "000000", NEW_PIN);
                    return null;
                });

        assertThat(authService.login(PHONE, NEW_PIN, DEVICE).getAccessToken()).isNotBlank();
    }

    @Test
    @DisplayName("잠긴 뒤 PIN을 재설정하면 새 PIN으로 바로 로그인할 수 있다")
    void resetPinUnlocks() {
        when(otpService.verify(any(), any(), any())).thenReturn(true);
        for (int i = 0; i < 5; i++) {
            assertFails(ErrorCode.LOGIN_FAILED, () -> authService.login(PHONE, WRONG_PIN, DEVICE));
        }
        assertFails(ErrorCode.PIN_LOCKED, () -> authService.login(PHONE, PIN, DEVICE));

        authService.resetPin(PHONE, "000000", NEW_PIN);

        assertThat(authService.login(PHONE, NEW_PIN, DEVICE).getAccessToken()).isNotBlank();
    }

    @Test
    @DisplayName("PIN 변경에 성공하면 그전의 실패 횟수를 지운다")
    void changePinClearsFailures() {
        for (int i = 0; i < 4; i++) {
            assertFails(ErrorCode.PIN_MISMATCH, () -> authService.changePin(userId, WRONG_PIN, NEW_PIN));
        }

        authService.changePin(userId, PIN, NEW_PIN);

        assertThat(userPin().getFailedCount()).isZero();
        assertFails(ErrorCode.LOGIN_FAILED, () -> authService.login(PHONE, WRONG_PIN, DEVICE));
        assertThat(authService.login(PHONE, NEW_PIN, DEVICE).getAccessToken()).isNotBlank();
    }

    @Test
    @DisplayName("PIN 잠금 조회에도 5초의 조회 제한 시간이 걸린다")
    void pinLockQueryHasTimeout() {
        LockQueryTimeouts.SECONDS.clear();

        authService.login(PHONE, PIN, DEVICE);

        assertThat(LockQueryTimeouts.SECONDS).containsExactly(5);
    }

    @Test
    @DisplayName("이미 쓴 리프레시 토큰을 다시 쓰면 거부하고, 거기서 이어진 토큰도 폐기한다")
    void reuseRevokesFamily() {
        String first = refreshTokenService.issueAfterLogin(userId, DEVICE);
        Tokens rotated = refreshTokenService.rotate(first, DEVICE);
        String second = rotated.getRefreshToken();

        assertFails(ErrorCode.REFRESH_INVALID, () -> refreshTokenService.rotate(first, DEVICE));

        assertThat(statusOf(second)).isEqualTo(RefreshToken.Status.REVOKED);
        assertFails(ErrorCode.REFRESH_INVALID, () -> refreshTokenService.rotate(second, DEVICE));
    }

    @Test
    @DisplayName("DB에서 만료된 리프레시 토큰은 폐기 상태로 남는다")
    void expiredTokenIsRevoked() {
        String token = refreshTokenService.issueAfterLogin(userId, DEVICE);
        jdbcTemplate.update("UPDATE refresh_token SET expires_at = ?", LocalDateTime.now().minusDays(1));

        assertFails(ErrorCode.INTERNAL_SERVER_ERROR, () -> refreshTokenService.rotate(token, DEVICE));

        assertThat(statusOf(token)).isEqualTo(RefreshToken.Status.REVOKED);
    }

    private static void assertFails(ErrorCode expected, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(AppException.class,
                exception -> assertThat(exception.getErrorCode()).isEqualTo(expected));
    }

    private UserPin userPin() {
        return userPinRepository.findAll().get(0);
    }

    private RefreshToken.Status statusOf(String token) {
        return refreshTokenRepository.findByJti(jwtProvider.extractJti(token)).orElseThrow().getStatus();
    }
}
