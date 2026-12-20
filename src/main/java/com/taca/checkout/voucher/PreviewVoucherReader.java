package com.taca.checkout.voucher;

import com.taca.checkout.platform.CheckoutException;
import com.taca.checkout.platform.UuidBinary;
import com.taca.checkout.pricing.CheckoutCalculator;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Read-only voucher eligibility for preview. Holds are created by place. */
@Service
public class PreviewVoucherReader {
    private final JdbcTemplate jdbc;
    public PreviewVoucherReader(JdbcTemplate jdbc) { this.jdbc=jdbc; }

    @Transactional(readOnly=true)
    public Result read(UUID buyer,List<String> ids) {
        List<Entry> entries=new ArrayList<>();
        List<Map<String,Object>> warnings=new ArrayList<>();
        var seen=new HashSet<UUID>();
        var slots=new HashSet<String>();
        for (String raw:ids.stream().sorted().toList()) {
            UUID id;
            try { id=UUID.fromString(raw); } catch (RuntimeException e) { throw invalid(); }
            if (!id.toString().equals(raw) || !seen.add(id)) throw invalid();
            List<Map<String,Object>> rows=jdbc.query("SELECT * FROM vouchers WHERE id=?",
                    (rs,n)->VoucherManagementService.row(rs),UuidBinary.encode(id));
            if (rows.size()!=1) throw invalid();
            Map<String,Object> row=rows.getFirst();
            Instant now=Instant.now();
            if (!"ACTIVE".equals(row.get("status")) || Instant.parse((String)row.get("starts_at")).isAfter(now)
                    || !Instant.parse((String)row.get("expires_at")).isAfter(now)) throw invalid();
            var scope=CheckoutCalculator.Scope.valueOf((String)row.get("scope"));
            String slot=scope+":"+row.get("shop_id");
            if (!slots.add(slot)) throw new CheckoutException("CHECKOUT_VOUCHER_SLOT_CONFLICT",HttpStatus.BAD_REQUEST,"Voucher slot conflict");
            Number limit=(Number)row.get("usage_limit");
            Integer used=jdbc.queryForObject("SELECT COUNT(*) FROM voucher_redemptions WHERE voucher_id=? AND user_id=? AND status IN ('HELD','REDEEMED')",
                    Integer.class,UuidBinary.encode(id),UuidBinary.encode(buyer));
            if (limit!=null && ((Number)row.get("used_count")).longValue()>=limit.longValue() || used!=null && used>0) {
                warnings.add(Map.of("code","VOUCHER_NOT_APPLICABLE","voucher_id",raw,"voucher_code",row.get("code")));
                continue;
            }
            Number max=(Number)row.get("max_discount_amount");
            var spec=new CheckoutCalculator.Voucher(raw,scope,(String)row.get("shop_id"),
                    CheckoutCalculator.DiscountType.valueOf((String)row.get("discount_type")),
                    ((Number)row.get("value")).longValue(),((Number)row.get("min_order")).longValue(),
                    max==null?null:max.longValue());
            entries.add(new Entry(spec,(String)row.get("code"),((Number)row.get("version")).longValue()));
        }
        return new Result(List.copyOf(entries),List.copyOf(warnings));
    }
    private static CheckoutException invalid() {
        return new CheckoutException("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST,"Voucher invalid");
    }
    public record Entry(CheckoutCalculator.Voucher voucher,String code,long version) {}
    public record Result(List<Entry> entries,List<Map<String,Object>> warnings) {}
}
