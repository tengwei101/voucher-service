package com.prizm.campaign;

import com.prizm.campaign.dto.RedeemResponse;
import com.prizm.campaign.service.VoucherService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Per-user redemption limit. Each test builds its own campaign and vouchers
 * (ids from 1000 up) so tests do not depend on each other or on seed data,
 * except where a test is explicitly about the seed data.
 */
@SpringBootTest
class RedemptionLimitTest {

    private static final AtomicLong NEXT_ID = new AtomicLong(1000);

    @Autowired
    private VoucherService voucherService;

    @Autowired
    private JdbcTemplate jdbc;

    /** Campaign created without naming the limit column, so it gets the schema default. */
    private long campaignWithDefaultLimit(int stock) {
        long id = NEXT_ID.incrementAndGet();
        jdbc.update("INSERT INTO campaign (id, name, client_code, total_stock, remaining_stock, active) "
                + "VALUES (?, 'Test', 'TEST', ?, ?, TRUE)", id, stock, stock);
        return id;
    }

    private long campaignWithLimit(int stock, int limit) {
        long id = campaignWithDefaultLimit(stock);
        jdbc.update("UPDATE campaign SET max_redemptions_per_user = ? WHERE id = ?", limit, id);
        return id;
    }

    private String voucher(long campaignId) {
        long id = NEXT_ID.incrementAndGet();
        String code = "T-" + id;
        jdbc.update("INSERT INTO voucher (id, campaign_id, code, status) VALUES (?, ?, ?, 'ACTIVE')",
                id, campaignId, code);
        return code;
    }

    @Test
    void defaultLimitIsTwo() {
        long c = campaignWithDefaultLimit(10);

        assertEquals("OK", voucherService.redeem(voucher(c), "alice").getResult());
        assertEquals("OK", voucherService.redeem(voucher(c), "alice").getResult());

        RedeemResponse third = voucherService.redeem(voucher(c), "alice");
        assertEquals("FAILED", third.getResult());
        assertTrue(third.getMessage().contains("limit"), third.getMessage());
    }

    @Test
    void campaignCanSetItsOwnLimit() {
        long c = campaignWithLimit(10, 1);

        assertEquals("OK", voucherService.redeem(voucher(c), "bob").getResult());
        assertEquals("FAILED", voucherService.redeem(voucher(c), "bob").getResult());
    }

    @Test
    void limitIsPerUser() {
        long c = campaignWithLimit(10, 1);

        assertEquals("OK", voucherService.redeem(voucher(c), "carol").getResult());
        assertEquals("OK", voucherService.redeem(voucher(c), "dave").getResult());
    }

    @Test
    void limitIsPerCampaign() {
        long a = campaignWithLimit(10, 1);
        long b = campaignWithLimit(10, 1);

        assertEquals("OK", voucherService.redeem(voucher(a), "erin").getResult());
        assertEquals("OK", voucherService.redeem(voucher(b), "erin").getResult());
    }

    @Test
    void rejectedRedeemLeavesVoucherAndStockUntouched() {
        long c = campaignWithLimit(10, 1);
        voucherService.redeem(voucher(c), "frank");

        String code = voucher(c);
        assertEquals("FAILED", voucherService.redeem(code, "frank").getResult());

        assertEquals("ACTIVE", jdbc.queryForObject(
                "SELECT status FROM voucher WHERE code = ?", String.class, code));
        assertEquals(9, jdbc.queryForObject(
                "SELECT remaining_stock FROM campaign WHERE id = ?", Integer.class, c));
    }

    @Test
    void voidedRedemptionDoesNotCountTowardLimit() {
        long c = campaignWithLimit(10, 1);
        String first = voucher(c);
        assertEquals("OK", voucherService.redeem(first, "grace").getResult());

        voucherService.voidVoucher(first);

        assertEquals("OK", voucherService.redeem(voucher(c), "grace").getResult());
    }

    /**
     * Seed data: user-99 has one REDEEMED and one VOID redemption on campaign 1.
     * Only the REDEEMED one counts, so with the default limit of 2 they get one more.
     */
    @Test
    void seededUser99HasOneRedemptionLeftOnCampaign1() {
        assertEquals("OK", voucherService.redeem("RAYA-0002", "user-99").getResult());
        assertEquals("FAILED", voucherService.redeem("RAYA-0003", "user-99").getResult());
    }
}
