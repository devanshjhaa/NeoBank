package com.neobank.wallet.repository;

import com.neobank.wallet.entity.Wallet;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface WalletRepository extends JpaRepository<Wallet, Long> {

    Optional<Wallet> findByUserId(Long userId);

    @Query(value = "SELECT * FROM wallets WHERE user_id = :userId FOR UPDATE", nativeQuery = true)
    Optional<Wallet> findByUserIdForUpdate(@Param("userId") Long userId);

    @Query(value = """
            SELECT * FROM wallets
             WHERE user_id IN (:userIds)
             ORDER BY id
             FOR UPDATE
            """, nativeQuery = true)
    List<Wallet> findByUserIdsForUpdate(@Param("userIds") Collection<Long> userIds);
}
