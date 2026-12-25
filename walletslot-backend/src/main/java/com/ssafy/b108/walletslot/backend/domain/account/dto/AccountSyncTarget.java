package com.ssafy.b108.walletslot.backend.domain.account.dto;

/**
 * 거래 동기화가 금융망에 물어볼 때 필요한 계좌 정보. 트랜잭션 밖에서 쓰므로 엔티티 대신 값만 담는다.
 */
public record AccountSyncTarget(
        Long accountId,
        String encryptedAccountNo,
        Long lastSyncedTransactionUniqueNo,
        Long userId,
        String userKey
) {
}
