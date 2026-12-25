package com.ssafy.b108.walletslot.backend.domain.account.repository;

import com.ssafy.b108.walletslot.backend.domain.account.dto.AccountSyncTarget;
import com.ssafy.b108.walletslot.backend.domain.account.entity.Account;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.Slot;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.hibernate.jpa.AvailableHints;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface AccountRepository extends JpaRepository<Account, Long> {

    /**
     * 계좌 잠금을 기다리는 최대 시간. 잠금을 쥔 트랜잭션은 외부 호출 없이 DB 작업만 하므로 보통은 훨씬 빨리 풀린다.
     * MySQL에서는 Hibernate의 잠금 대기 힌트(jakarta.persistence.lock.timeout)가 밀리초 값을 지원하지 않아 조회 제한 시간으로 건다.
     */
    String LOCK_WAIT_MILLIS = "5000";

    List<Account> findByUser(User user);
    Optional<Account> findByUserAndIsPrimaryTrue(User user);
    Optional<Account> findByUuid(String uuid);
    void deleteByUuid(String uuid);

    Optional<Account> findByUserIdAndUuid(Long userId, String uuid);

    // 권한 체크 등에 유용 (선택)
    boolean existsByUuidAndUser_Id(String uuid, Long userId);

    /**
     * 한 계좌의 슬롯과 거래를 바꾸는 트랜잭션은 모두 이 조회(또는 {@link #findByIdForUpdate})로 시작한다.
     * 그래야 같은 계좌의 변경이 차례로 처리되어 슬롯 행을 서로 다른 순서로 잠그거나 덮어쓰지 않는다.
     * 다른 조회를 먼저 하면 REPEATABLE READ에서 잠금을 기다리기 전의 값을 읽게 되므로, 반드시 첫 조회여야 한다.
     * uuid만으로 찾지 않는다. 스키마(exec/schema.sql)의 유니크 키가 (user_id, uuid)라서, uuid만 쓰면 MySQL이 테이블을 훑으며 다른 계좌의 행까지 잠글 수 있다.
     * 잠금은 {@link #LOCK_WAIT_MILLIS}까지만 기다리고, 넘으면 예외가 나 요청은 409로 끝난다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = AvailableHints.HINT_SPEC_QUERY_TIMEOUT, value = LOCK_WAIT_MILLIS))
    @Query("select a from Account a where a.user.id = :userId and a.uuid = :uuid")
    Optional<Account> findByUserIdAndUuidForUpdate(@Param("userId") Long userId, @Param("uuid") String uuid);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = AvailableHints.HINT_SPEC_QUERY_TIMEOUT, value = LOCK_WAIT_MILLIS))
    @Query("select a from Account a where a.id = :id")
    Optional<Account> findByIdForUpdate(@Param("id") Long id);

    // 거래 동기화 대상 전체 (사용자별 조회 없이 쿼리 한 번으로)
    @Query("""
           select new com.ssafy.b108.walletslot.backend.domain.account.dto.AccountSyncTarget(
                  a.id, a.encryptedAccountNo, a.lastSyncedTransactionUniqueNo, u.id, u.userKey)
             from Account a
             join a.user u
            order by u.id, a.id
           """)
    List<AccountSyncTarget> findAllSyncTargets();
}
