package com.taca.checkout.voucher;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.taca.checkout.platform.ActorContext;
import com.taca.checkout.platform.CheckoutException;
import com.taca.checkout.platform.UuidBinary;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;

class VoucherAuditFixesTest {

    @SuppressWarnings("unchecked")
    @Test
    void buyerVoucherListDoesNotThrow503ForFreeshipWithCartId() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        VoucherCartClient carts = mock(VoucherCartClient.class);
        BuyerVoucherService service = new BuyerVoucherService(jdbc, carts);
        UUID buyer = UUID.randomUUID();
        UUID voucherId = UUID.randomUUID();
        Instant now = Instant.now();

        when(carts.read(buyer, "cart-1", null, "req-1"))
                .thenReturn(new VoucherCartClient.Cart(List.of(
                        new VoucherCartClient.CartItem("item-1", UUID.randomUUID().toString(), 300_000))));
        when(jdbc.query(startsWith("SELECT * FROM vouchers WHERE status IN"), any(RowMapper.class)))
                .thenReturn(List.of(new LinkedHashMap<>(Map.ofEntries(
                        Map.entry("voucher_id", voucherId.toString()),
                        Map.entry("code", "FREESHIP50"),
                        Map.entry("scope", "FREESHIP"),
                        Map.entry("title", "Freeship 50%"),
                        Map.entry("discount_type", "PERCENT"),
                        Map.entry("value", 50L),
                        Map.entry("max_discount_amount", 30_000L),
                        Map.entry("min_order", 200_000L),
                        Map.entry("usage_limit", 100),
                        Map.entry("used_count", 5),
                        Map.entry("starts_at", now.minus(1, ChronoUnit.DAYS).toString()),
                        Map.entry("expires_at", now.plus(5, ChronoUnit.DAYS).toString()),
                        Map.entry("status", "ACTIVE"),
                        Map.entry("version", 1L)
                ))));
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM voucher_redemptions"), eq(Integer.class),
                any(byte[].class), any(byte[].class))).thenReturn(0);

        BuyerVoucherService.Page page = service.list(buyer, "cart-1", null, null, null, "AVAILABLE", 1, 20, "req-1");
        assertEquals(1, page.total());
        Map<String, Object> row = page.data().getFirst();
        assertEquals(Boolean.TRUE, row.get("eligible"));
        assertNull(row.get("ineligible_reason"));
        assertNull(row.get("discount_amount"));
    }

    @Test
    void buyerVoucherValidateReturnsEligibleNullAmountForFreeshipAndEnforcesMinOrder() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        VoucherCartClient carts = mock(VoucherCartClient.class);
        BuyerVoucherService service = new BuyerVoucherService(jdbc, carts);
        UUID buyer = UUID.randomUUID();
        UUID voucherId = UUID.randomUUID();
        Instant now = Instant.now();

        Map<String, Object> voucherRow = new LinkedHashMap<>(Map.ofEntries(
                Map.entry("voucher_id", voucherId.toString()),
                Map.entry("code", "FREESHIP50"),
                Map.entry("scope", "FREESHIP"),
                Map.entry("discount_type", "FREESHIP"),
                Map.entry("value", 30_000L),
                Map.entry("min_order", 200_000L),
                Map.entry("usage_limit", 10),
                Map.entry("used_count", 0),
                Map.entry("starts_at", now.minus(1, ChronoUnit.DAYS).toString()),
                Map.entry("expires_at", now.plus(5, ChronoUnit.DAYS).toString()),
                Map.entry("status", "ACTIVE"),
                Map.entry("version", 1L)
        ));
        when(jdbc.query(startsWith("SELECT * FROM vouchers WHERE code=?"), any(RowMapper.class), eq("FREESHIP50")))
                .thenReturn(List.of(voucherRow));
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM voucher_redemptions"), eq(Integer.class),
                any(byte[].class), any(byte[].class))).thenReturn(0);

        when(carts.read(buyer, "cart-1", null, "req-1"))
                .thenReturn(new VoucherCartClient.Cart(List.of(
                        new VoucherCartClient.CartItem("item-1", UUID.randomUUID().toString(), 250_000))));
        Map<String, Object> validRes = service.validate(buyer, "freeship50", "cart-1", null, null, "req-1");
        assertEquals(Boolean.TRUE, validRes.get("valid"));
        assertNull(validRes.get("discount_amount"));

        when(carts.read(buyer, "cart-1", null, "req-2"))
                .thenReturn(new VoucherCartClient.Cart(List.of(
                        new VoucherCartClient.CartItem("item-1", UUID.randomUUID().toString(), 100_000))));
        Map<String, Object> minOrderRes = service.validate(buyer, "freeship50", "cart-1", null, null, "req-2");
        assertEquals(Boolean.FALSE, minOrderRes.get("valid"));
        assertEquals("MIN_ORDER_NOT_MET", minOrderRes.get("reason"));
    }

    @Test
    void voucherManagementRejectsInvalidStatusAndScopeAndReturnsPagedMeta() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        VoucherManagementService service = new VoucherManagementService(jdbc);
        VoucherManagementController controller = new VoucherManagementController(service);

        assertEquals("CHECKOUT_INVALID_INPUT", assertThrows(CheckoutException.class,
                () -> service.listManagedPage(null, true, "BOGUS", null, null, 1, 20)).code());
        assertEquals("CHECKOUT_INVALID_INPUT", assertThrows(CheckoutException.class,
                () -> service.listManagedPage(null, true, null, null, "SHOP", 1, 20)).code());

        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM vouchers WHERE scope IN ('PLATFORM','FREESHIP')"),
                eq(Integer.class), any(Object[].class))).thenReturn(25);
        when(jdbc.queryForObject(contains("status='ACTIVE' AND expires_at>NOW(6)"), eq(Integer.class)))
                .thenReturn(12);
        when(jdbc.queryForObject(contains("scope='FREESHIP' AND status='ACTIVE'"), eq(Integer.class)))
                .thenReturn(4);
        when(jdbc.queryForObject(contains("COALESCE(SUM(used_count),0)"), eq(Long.class)))
                .thenReturn(88L);
        when(jdbc.queryForObject(contains("status='HELD'"), eq(Long.class))).thenReturn(3L);
        when(jdbc.queryForObject(contains("status='REDEEMED'"), eq(Long.class))).thenReturn(85L);
        when(jdbc.queryForObject(contains("status='RELEASED'"), eq(Long.class))).thenReturn(7L);
        when(jdbc.query(startsWith("SELECT * FROM vouchers WHERE"), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(ActorContext.ATTRIBUTE, new ActorContext(UUID.randomUUID(), "ADMIN", "VOUCHER_MANAGE", null));
        req.setAttribute("checkout.request_id", "req-admin");

        Map<String, Object> res = controller.adminList(null, null, null, 2, 20, req);
        @SuppressWarnings("unchecked")
        Map<String, Object> meta = (Map<String, Object>) res.get("meta");
        assertEquals(2, meta.get("page"));
        assertEquals(20, meta.get("size"));
        assertEquals(25, meta.get("total"));
        assertEquals(2, meta.get("total_pages"));
        assertEquals(12, meta.get("active_count"));
        assertEquals(4, meta.get("freeship_count"));
        assertEquals(88L, meta.get("total_redemptions"));
        assertEquals(3L, meta.get("reserved_count"));
        assertEquals(85L, meta.get("redeemed_count"));
        assertEquals(7L, meta.get("released_count"));
    }

    @Test
    void voucherRowExposesEffectiveStatusAndRemainingUsageForExpiredAndUnlimited() throws Exception {
        ResultSet rs = mock(ResultSet.class);
        UUID id = UUID.randomUUID();
        Instant past = Instant.now().minus(1, ChronoUnit.DAYS);
        when(rs.getBytes("id")).thenReturn(UuidBinary.encode(id));
        when(rs.getString("code")).thenReturn("OLD10");
        when(rs.getString("scope")).thenReturn("PLATFORM");
        when(rs.getBytes("shop_id")).thenReturn(null);
        when(rs.getString("title")).thenReturn("Old");
        when(rs.getString("discount_type")).thenReturn("FIXED");
        when(rs.getLong("value")).thenReturn(10_000L);
        when(rs.getObject("max_discount_amount")).thenReturn(null);
        when(rs.getLong("min_order")).thenReturn(0L);
        when(rs.getObject("usage_limit")).thenReturn(null);
        when(rs.getInt("used_count")).thenReturn(5);
        when(rs.getTimestamp("starts_at")).thenReturn(Timestamp.from(past.minus(2, ChronoUnit.DAYS)));
        when(rs.getTimestamp("expires_at")).thenReturn(Timestamp.from(past));
        when(rs.getString("status")).thenReturn("ACTIVE");
        when(rs.getLong("version")).thenReturn(2L);

        Map<String, Object> row = VoucherManagementService.row(rs);
        assertEquals("ACTIVE", row.get("status"));
        assertEquals("EXPIRED", row.get("effective_status"));
        assertNull(row.get("remaining_usage"));
    }
}
