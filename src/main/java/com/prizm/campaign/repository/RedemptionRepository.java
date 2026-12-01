package com.prizm.campaign.repository;

import com.prizm.campaign.model.Redemption;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface RedemptionRepository extends JpaRepository<Redemption, Long> {

    List<Redemption> findByVoucherId(Long voucherId);

    List<Redemption> findByCampaignId(Long campaignId);

    /**
     * Redemptions that count toward a user's per-campaign limit: every redemption
     * whose voucher has not since been voided (voiding reverses the redemption).
     */
    @Query("SELECT COUNT(r) FROM Redemption r, Voucher v "
            + "WHERE v.id = r.voucherId AND r.campaignId = :campaignId "
            + "AND r.userId = :userId AND v.status <> 'VOID'")
    long countCountedRedemptions(@Param("campaignId") Long campaignId, @Param("userId") String userId);
}
