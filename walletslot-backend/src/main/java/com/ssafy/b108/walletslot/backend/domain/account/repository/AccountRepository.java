package com.ssafy.b108.walletslot.backend.domain.account.repository;

import com.ssafy.b108.walletslot.backend.domain.account.dto.AccountSyncTarget;
import com.ssafy.b108.walletslot.backend.domain.account.entity.Account;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.Slot;
import com.ssafy.b108.walletslot.backend.domain.user.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

public interface AccountRepository extends JpaRepository<Account, Long> {
    List<Account> findByUser(User user);
    Optional<Account> findByUserAndIsPrimaryTrue(User user);
    Optional<Account> findByUuid(String uuid);
    void deleteByUuid(String uuid);

    Optional<Account> findByUserIdAndUuid(Long userId, String uuid);

    // 권한 체크 등에 유용 (선택)
    boolean existsByUuidAndUser_Id(String uuid, Long userId);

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
