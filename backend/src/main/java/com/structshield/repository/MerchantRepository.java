package com.structshield.repository;

import com.structshield.domain.Merchant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface MerchantRepository extends JpaRepository<Merchant, UUID> {
    Optional<Merchant> findByUpiId(String upiId);
    Page<Merchant> findAllByOrderByAggregateRiskScoreDesc(Pageable pageable);

    /**
     * Creates the merchant unless one with this UPI ID exists. Safe when several detection threads
     * see the same new merchant at once: the loser waits for the winner's insert and does nothing,
     * instead of failing on the unique constraint.
     */
    @Modifying
    @Query(value = "INSERT INTO merchant (id, name, upi_id, aggregate_risk_score, created_at) "
            + "VALUES (:id, :name, :upiId, 0, now()) ON CONFLICT (upi_id) DO NOTHING", nativeQuery = true)
    int insertIfAbsent(@Param("id") UUID id, @Param("name") String name, @Param("upiId") String upiId);

    /**
     * Raises the aggregate risk score to {@code score} if it is currently lower. A single conditional
     * UPDATE, so concurrent clusters for the same merchant cannot overwrite a higher score with a lower one.
     */
    @Modifying
    @Query("UPDATE Merchant m SET m.aggregateRiskScore = :score WHERE m.id = :id AND m.aggregateRiskScore < :score")
    int raiseAggregateRiskScore(@Param("id") UUID id, @Param("score") BigDecimal score);
}
