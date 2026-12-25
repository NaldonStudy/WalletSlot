package com.ssafy.b108.walletslot.backend.domain.slot.repository;

import com.ssafy.b108.walletslot.backend.domain.account.entity.Account;
import com.ssafy.b108.walletslot.backend.domain.slot.entity.Slot;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface SlotRepository extends JpaRepository<Slot, Long> {
    Optional<Slot> findByUuid(String uuid);
    Slot findByName(String name); // 이거는 못찾아도 에러 발생시키면 안돼서 그냥 Slot 객체 반환하도록 작성
    List<Slot> findByIdNot(Long id);

    /**
     * slot은 모든 사용자가 함께 쓰는 행이라, 읽고 더해서 저장하지 않고 DB에서 바로 더한다.
     * 한 트랜잭션에서 여러 슬롯을 바꿀 때는 id 순서로 부른다. (서로 반대 순서로 잠그면 교착된다)
     */
    @Modifying
    @Query("update Slot s set s.rank = s.rank + 1 where s.id = :id")
    void increaseRank(@Param("id") Long id);

    @Modifying
    @Query("update Slot s set s.rank = s.rank - 1 where s.id = :id")
    void decreaseRank(@Param("id") Long id);
}
