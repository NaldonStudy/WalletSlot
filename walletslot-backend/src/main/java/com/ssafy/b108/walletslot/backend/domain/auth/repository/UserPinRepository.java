package com.ssafy.b108.walletslot.backend.domain.auth.repository;

import com.ssafy.b108.walletslot.backend.domain.auth.entity.UserPin;
import com.ssafy.b108.walletslot.backend.domain.account.repository.AccountRepository;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.hibernate.jpa.AvailableHints;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface UserPinRepository extends JpaRepository<UserPin, Long> {

    /** 실패 횟수를 읽고 더해서 저장하므로, 동시에 틀려도 모두 세도록 행을 잠그고 읽는다. 계좌 잠금과 같은 시간까지만 기다린다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = AvailableHints.HINT_SPEC_QUERY_TIMEOUT, value = AccountRepository.LOCK_WAIT_MILLIS))
    @Query("select p from UserPin p where p.user.id = :userId")
    Optional<UserPin> findByUserIdForUpdate(@Param("userId") Long userId);
}
