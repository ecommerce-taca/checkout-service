package com.taca.checkout.voucher;

import com.taca.checkout.platform.CheckoutException;
import com.taca.checkout.platform.UuidBinary;
import com.taca.checkout.platform.UuidV7;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Holds all voucher usages in the checkout DB transaction, always locking by voucher ID. */
@Service
public final class VoucherRedemptionService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final Clock clock;
    @Autowired
    public VoucherRedemptionService(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this(jdbc, transactions, Clock.systemUTC());
    }
    VoucherRedemptionService(JdbcTemplate jdbc, TransactionTemplate transactions, Clock clock) {
        this.jdbc=jdbc; this.transactions=transactions; this.clock=clock;
    }

    public void hold(UUID groupId, UUID buyerId, Map<UUID, Long> discounts) {
        hold(groupId,buyerId,discounts,Map.of());
    }

    public void hold(UUID groupId, UUID buyerId, Map<UUID, Long> discounts, Map<UUID,Long> versions) {
        if (groupId == null || buyerId == null || discounts == null) throw new IllegalArgumentException("Missing hold input");
        List<UUID> ids = sorted(discounts.keySet());
        transactions.executeWithoutResult(tx -> {
            byte[] group = UuidBinary.encode(groupId), buyer = UuidBinary.encode(buyerId);
            Integer owned = jdbc.queryForObject("SELECT COUNT(*) FROM checkout_groups WHERE id=? AND buyer_user_id=?",
                    Integer.class, group, buyer);
            if (owned == null || owned != 1) throw invalid();
            for (UUID id : ids) {
                Long amount = discounts.get(id);
                if (amount == null || amount < 0) throw invalid();
                byte[] key = UuidBinary.encode(id);
                List<VoucherRow> rows = jdbc.query("SELECT code,scope,status,starts_at,expires_at,used_count,usage_limit,version FROM vouchers WHERE id=? FOR UPDATE",
                        (rs,n)->new VoucherRow(rs.getString(1),rs.getString(2),rs.getString(3),
                                rs.getTimestamp(4).toInstant(),rs.getTimestamp(5).toInstant(),rs.getInt(6),
                                (Integer)rs.getObject(7),rs.getLong(8)), key);
                if (rows.size()!=1) throw invalid();
                VoucherRow voucher=rows.getFirst();
                if (versions.containsKey(id) && versions.get(id)!=voucher.version)
                    throw new CheckoutException("CHECKOUT_PRICE_CHANGED",HttpStatus.CONFLICT,"Voucher changed");
                Integer prior = jdbc.queryForObject("SELECT COUNT(*) FROM voucher_redemptions WHERE voucher_id=? AND checkout_group_id=?",
                        Integer.class,key,group);
                if (prior != null && prior > 0) {
                    List<Boolean> matches = jdbc.query("SELECT status,discount_amount,user_id FROM voucher_redemptions WHERE voucher_id=? AND checkout_group_id=?",
                            (rs,n)->(rs.getString(1).equals("HELD") || rs.getString(1).equals("REDEEMED"))
                                    && rs.getLong(2)==amount && java.util.Arrays.equals(rs.getBytes(3),buyer),key,group);
                    if (matches.size()==1 && matches.getFirst()) continue;
                    throw invalid();
                }
                Instant now=clock.instant();
                if (!voucher.status.equals("ACTIVE") || now.isBefore(voucher.starts) || !now.isBefore(voucher.expires)) throw invalid();
                Integer alreadyUsed=jdbc.queryForObject("SELECT COUNT(*) FROM voucher_redemptions WHERE voucher_id=? AND user_id=? AND status IN ('HELD','REDEEMED')",
                        Integer.class,key,buyer);
                if (alreadyUsed != null && alreadyUsed > 0) throw limit();
                int updated=jdbc.update("UPDATE vouchers SET used_count=used_count+1 WHERE id=? AND (usage_limit IS NULL OR used_count<usage_limit)",key);
                if (updated!=1) throw limit();
                jdbc.update("INSERT INTO voucher_redemptions (id,voucher_id,checkout_group_id,user_id,scope,code_snapshot,discount_amount,status) VALUES (?,?,?,?,?,?,?,'HELD')",
                        UuidBinary.encode(UuidV7.generate()),key,group,buyer,voucher.scope,voucher.code,amount);
            }
        });
    }

    public void redeem(UUID groupId, Map<UUID, UUID> orderByVoucher) {
        transition(groupId, sorted(orderByVoucher.keySet()), "REDEEMED", orderByVoucher);
    }
    public void release(UUID groupId, List<UUID> voucherIds) {
        transition(groupId, sorted(voucherIds), "RELEASED", Map.of());
    }
    private void transition(UUID groupId, List<UUID> ids, String target, Map<UUID, UUID> orders) {
        if (groupId==null) throw new IllegalArgumentException("Missing group");
        transactions.executeWithoutResult(tx -> {
            byte[] group=UuidBinary.encode(groupId);
            for (UUID id:ids) {
                byte[] key=UuidBinary.encode(id);
                List<Integer> locked=jdbc.query("SELECT used_count FROM vouchers WHERE id=? FOR UPDATE",(rs,n)->rs.getInt(1),key);
                if (locked.size()!=1) throw invalid();
                List<String> states=jdbc.query("SELECT status FROM voucher_redemptions WHERE voucher_id=? AND checkout_group_id=? FOR UPDATE",
                        (rs,n)->rs.getString(1),key,group);
                if (states.size()!=1) throw invalid();
                String state=states.getFirst();
                if (state.equals(target)) continue;
                if (!state.equals("HELD") && !(target.equals("RELEASED") && state.equals("REDEEMED"))) throw invalid();
                if (target.equals("REDEEMED")) {
                    UUID order=orders.get(id);
                    jdbc.update("UPDATE voucher_redemptions SET status='REDEEMED',order_id=?,redeemed_at=? WHERE voucher_id=? AND checkout_group_id=? AND status='HELD'",
                            order==null?null:UuidBinary.encode(order),Timestamp.from(clock.instant()),key,group);
                } else {
                    jdbc.update("UPDATE voucher_redemptions SET status='RELEASED',released_at=? WHERE voucher_id=? AND checkout_group_id=? AND status IN ('HELD','REDEEMED')",
                            Timestamp.from(clock.instant()),key,group);
                    int changed=jdbc.update("UPDATE vouchers SET used_count=used_count-1 WHERE id=? AND used_count>0",key);
                    if (changed!=1) throw new IllegalStateException("Voucher usage underflow");
                }
            }
        });
    }
    private static List<UUID> sorted(Iterable<UUID> ids) {
        List<UUID> result=new ArrayList<>();
        ids.forEach(result::add);
        if (result.stream().anyMatch(id->id==null) || result.size()!=result.stream().distinct().count()) throw new IllegalArgumentException("Invalid voucher IDs");
        result.sort(Comparator.comparing(UUID::toString));
        return result;
    }
    private static CheckoutException limit() { return new CheckoutException("CHECKOUT_VOUCHER_LIMIT_REACHED",HttpStatus.CONFLICT,"Voucher limit reached"); }
    private static CheckoutException invalid() { return new CheckoutException("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST,"Invalid voucher use"); }
    private record VoucherRow(String code,String scope,String status,Instant starts,Instant expires,int used,Integer limit,long version) {}
}
