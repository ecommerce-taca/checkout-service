package com.taca.checkout.voucher;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.taca.checkout.platform.ActorContext;
import com.taca.checkout.platform.CheckoutException;
import com.taca.checkout.platform.UuidBinary;
import com.taca.checkout.pricing.CheckoutCalculator;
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

    @SuppressWarnings("unchecked")
    @Test
    void freeshipEligibilityConsistentBetweenBuyerVoucherServiceAndCheckoutCalculator() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        VoucherCartClient carts = mock(VoucherCartClient.class);
        BuyerVoucherService service = new BuyerVoucherService(jdbc, carts);
        CheckoutCalculator calculator = new CheckoutCalculator();
        UUID buyer = UUID.randomUUID();
        UUID voucherId = UUID.randomUUID();
        String shopA = UUID.randomUUID().toString();
        String shopB = UUID.randomUUID().toString();
        Instant now = Instant.now();

        Map<String, Object> row = new LinkedHashMap<>(Map.ofEntries(
                Map.entry("voucher_id", voucherId.toString()),
                Map.entry("code", "FS200K"),
                Map.entry("scope", "FREESHIP"),
                Map.entry("discount_type", "FREESHIP"),
                Map.entry("value", 30_000L),
                Map.entry("min_order", 200_000L),
                Map.entry("usage_limit", 100),
                Map.entry("used_count", 0),
                Map.entry("starts_at", now.minus(1, ChronoUnit.DAYS).toString()),
                Map.entry("expires_at", now.plus(5, ChronoUnit.DAYS).toString()),
                Map.entry("status", "ACTIVE"),
                Map.entry("version", 1L)
        ));
        CheckoutCalculator.Voucher calcVoucher = new CheckoutCalculator.Voucher(
                voucherId.toString(), CheckoutCalculator.Scope.FREESHIP, null,
                CheckoutCalculator.DiscountType.FREESHIP, 30_000L, 200_000L, null);

        when(jdbc.query(startsWith("SELECT * FROM vouchers WHERE code=?"), any(RowMapper.class), eq("FS200K")))
                .thenReturn(List.of(row));
        when(jdbc.query(startsWith("SELECT * FROM vouchers WHERE status IN"), any(RowMapper.class)))
                .thenReturn(List.of(row));
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM voucher_redemptions"), eq(Integer.class),
                any(byte[].class), any(byte[].class))).thenReturn(0);

        // Case 1: subtotal == min_order (200_000), shippingFee < min_order (25_000) -> eligible in both
        when(carts.read(buyer, "cart-1", null, "req-eq"))
                .thenReturn(new VoucherCartClient.Cart(List.of(new VoucherCartClient.CartItem("i1", shopA, 200_000))));
        assertEquals(Boolean.TRUE, service.validate(buyer, "FS200K", "cart-1", null, null, "req-eq").get("valid"));
        assertEquals(Boolean.TRUE, service.list(buyer, "cart-1", null, "FREESHIP", null, "AVAILABLE", 1, 20, "req-eq")
                .data().getFirst().get("eligible"));
        CheckoutCalculator.Result eqResult = calculator.calculate(
                List.of(new CheckoutCalculator.Shop(shopA, 25_000, List.of(new CheckoutCalculator.Item("i1", 200_000, 1, 0)))),
                List.of(calcVoucher));
        assertEquals(25_000L, eqResult.freeshipDiscount());
        assertTrue(eqResult.warnings().isEmpty());

        // Case 2: shipBase > min_order (250_000), subtotal < min_order (150_000) -> ineligible in both
        when(carts.read(buyer, "cart-1", null, "req-lt"))
                .thenReturn(new VoucherCartClient.Cart(List.of(new VoucherCartClient.CartItem("i1", shopA, 150_000))));
        Map<String, Object> ltValidate = service.validate(buyer, "FS200K", "cart-1", null, null, "req-lt");
        assertEquals(Boolean.FALSE, ltValidate.get("valid"));
        assertEquals("MIN_ORDER_NOT_MET", ltValidate.get("reason"));
        Map<String, Object> ltList = service.list(buyer, "cart-1", null, "FREESHIP", null, "AVAILABLE", 1, 20, "req-lt")
                .data().getFirst();
        assertEquals(Boolean.FALSE, ltList.get("eligible"));
        assertEquals("MIN_ORDER_NOT_MET", ltList.get("ineligible_reason"));
        CheckoutCalculator.Result ltResult = calculator.calculate(
                List.of(new CheckoutCalculator.Shop(shopA, 250_000, List.of(new CheckoutCalculator.Item("i1", 150_000, 1, 0)))),
                List.of(calcVoucher));
        assertEquals(0L, ltResult.freeshipDiscount());
        assertEquals(List.of("VOUCHER_NOT_APPLICABLE:" + voucherId), ltResult.warnings());

        // Case 3: multi-shop combined subtotal >= min_order (120_000 + 100_000 = 220_000), shippingFee = 40_000 -> eligible in both
        when(carts.read(buyer, "cart-1", null, "req-multi"))
                .thenReturn(new VoucherCartClient.Cart(List.of(
                        new VoucherCartClient.CartItem("i1", shopA, 120_000),
                        new VoucherCartClient.CartItem("i2", shopB, 100_000))));
        assertEquals(Boolean.TRUE, service.validate(buyer, "FS200K", "cart-1", null, null, "req-multi").get("valid"));
        CheckoutCalculator.Result multiResult = calculator.calculate(
                List.of(
                        new CheckoutCalculator.Shop(shopA, 20_000, List.of(new CheckoutCalculator.Item("i1", 120_000, 1, 0))),
                        new CheckoutCalculator.Shop(shopB, 20_000, List.of(new CheckoutCalculator.Item("i2", 100_000, 1, 0)))),
                List.of(calcVoucher));
        assertEquals(30_000L, multiResult.freeshipDiscount());
        assertTrue(multiResult.warnings().isEmpty());
    }

    @Test
    void shopAndPlatformVoucherValidateMinOrderRemainUnchanged() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        VoucherCartClient carts = mock(VoucherCartClient.class);
        BuyerVoucherService service = new BuyerVoucherService(jdbc, carts);
        UUID buyer = UUID.randomUUID();
        String shopA = UUID.randomUUID().toString();
        String shopB = UUID.randomUUID().toString();
        Instant now = Instant.now();

        Map<String, Object> shopVoucher = new LinkedHashMap<>(Map.ofEntries(
                Map.entry("voucher_id", UUID.randomUUID().toString()),
                Map.entry("code", "SHOP50"),
                Map.entry("scope", "SHOP"),
                Map.entry("shop_id", shopA),
                Map.entry("discount_type", "FIXED"),
                Map.entry("value", 20_000L),
                Map.entry("min_order", 200_000L),
                Map.entry("usage_limit", 10),
                Map.entry("used_count", 0),
                Map.entry("starts_at", now.minus(1, ChronoUnit.DAYS).toString()),
                Map.entry("expires_at", now.plus(5, ChronoUnit.DAYS).toString()),
                Map.entry("status", "ACTIVE"),
                Map.entry("version", 1L)
        ));
        Map<String, Object> platformVoucher = new LinkedHashMap<>(Map.ofEntries(
                Map.entry("voucher_id", UUID.randomUUID().toString()),
                Map.entry("code", "PLAT50"),
                Map.entry("scope", "PLATFORM"),
                Map.entry("discount_type", "FIXED"),
                Map.entry("value", 50_000L),
                Map.entry("min_order", 300_000L),
                Map.entry("usage_limit", 10),
                Map.entry("used_count", 0),
                Map.entry("starts_at", now.minus(1, ChronoUnit.DAYS).toString()),
                Map.entry("expires_at", now.plus(5, ChronoUnit.DAYS).toString()),
                Map.entry("status", "ACTIVE"),
                Map.entry("version", 1L)
        ));

        when(jdbc.query(startsWith("SELECT * FROM vouchers WHERE code=?"), any(RowMapper.class), eq("SHOP50")))
                .thenReturn(List.of(shopVoucher));
        when(jdbc.query(startsWith("SELECT * FROM vouchers WHERE code=?"), any(RowMapper.class), eq("PLAT50")))
                .thenReturn(List.of(platformVoucher));
        when(jdbc.queryForObject(startsWith("SELECT COUNT(*) FROM voucher_redemptions"), eq(Integer.class),
                any(byte[].class), any(byte[].class))).thenReturn(0);
        when(carts.read(buyer, "cart-1", null, "req-1"))
                .thenReturn(new VoucherCartClient.Cart(List.of(
                        new VoucherCartClient.CartItem("i1", shopA, 150_000),
                        new VoucherCartClient.CartItem("i2", shopB, 150_000))));

        Map<String, Object> shopRes = service.validate(buyer, "SHOP50", "cart-1", shopA, null, "req-1");
        assertEquals(Boolean.FALSE, shopRes.get("valid"));
        assertEquals("MIN_ORDER_NOT_MET", shopRes.get("reason"));

        Map<String, Object> platRes = service.validate(buyer, "PLAT50", "cart-1", null, null, "req-1");
        assertEquals(Boolean.TRUE, platRes.get("valid"));
        assertEquals(50_000L, platRes.get("discount_amount"));
    }
}
