package com.structshield.repository;

import com.structshield.domain.Payer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface PayerRepository extends JpaRepository<Payer, UUID> {
    Optional<Payer> findByUpiHandle(String upiHandle);

    /**
     * Creates the payer unless one with this UPI handle exists (a payer can pay several merchants,
     * whose events may be processed on different detection threads at the same time).
     */
    @Modifying
    @Query(value = "INSERT INTO payer (id, upi_handle, device_hash, created_at) "
            + "VALUES (:id, :upiHandle, :deviceHash, now()) ON CONFLICT (upi_handle) DO NOTHING", nativeQuery = true)
    int insertIfAbsent(@Param("id") UUID id, @Param("upiHandle") String upiHandle, @Param("deviceHash") String deviceHash);
}
