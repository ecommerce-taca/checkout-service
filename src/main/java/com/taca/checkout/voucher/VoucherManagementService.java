package com.taca.checkout.voucher;

import com.taca.checkout.platform.CheckoutException;
import com.taca.checkout.platform.UuidBinary;
import com.taca.checkout.platform.UuidV7;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class VoucherManagementService {
    private final JdbcTemplate jdbc;
    public VoucherManagementService(JdbcTemplate jdbc) { this.jdbc=jdbc; }

    @Transactional
    public Map<String,Object> create(Map<String,Object> body, UUID actor, UUID shop, boolean admin) {
        Input input=parse(body, shop, admin);
        UUID id=UuidV7.generate();
        try {
            jdbc.update("INSERT INTO vouchers (id,code,scope,shop_id,title,discount_type,value,max_discount_amount,min_order,usage_limit,used_count,starts_at,expires_at,status,created_by,version,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,0,?,?,'ACTIVE',?,1,NOW(6),NOW(6))",
                    UuidBinary.encode(id),input.code,input.scope,shop==null?null:UuidBinary.encode(shop),input.title,
                    input.type,input.value,input.max,input.minimum,input.limit,Timestamp.from(input.starts),Timestamp.from(input.expires),UuidBinary.encode(actor));
        } catch (DuplicateKeyException e) { throw error("CHECKOUT_VOUCHER_CODE_EXISTS",HttpStatus.CONFLICT); }
        return get(id,shop,admin);
    }

    @Transactional
    public Map<String,Object> update(UUID id,Map<String,Object> body,UUID shop,boolean admin) {
        Input input=parse(body,shop,admin);
        long version=number(body,"version",1,Long.MAX_VALUE);
        Map<String,Object> current=get(id,shop,admin);
        if (!current.get("scope").equals(input.scope)) throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST);
        String oldCode=(String)current.get("code");
        if (!oldCode.equals(input.code)) {
            Integer count=jdbc.queryForObject("SELECT COUNT(*) FROM voucher_redemptions WHERE voucher_id=?",Integer.class,UuidBinary.encode(id));
            if (count!=null && count>0) throw error("CHECKOUT_VOUCHER_CODE_LOCKED",HttpStatus.CONFLICT);
        }
        try {
            int changed=jdbc.update("UPDATE vouchers SET code=?,title=?,discount_type=?,value=?,max_discount_amount=?,min_order=?,usage_limit=?,starts_at=?,expires_at=?,version=version+1,updated_at=NOW(6) WHERE id=? AND version=? AND (usage_limit IS NULL OR ? IS NULL OR used_count<=?)",
                    input.code,input.title,input.type,input.value,input.max,input.minimum,input.limit,Timestamp.from(input.starts),Timestamp.from(input.expires),
                    UuidBinary.encode(id),version,input.limit,input.limit);
            if (changed!=1) throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.CONFLICT);
        } catch (DuplicateKeyException e) { throw error("CHECKOUT_VOUCHER_CODE_EXISTS",HttpStatus.CONFLICT); }
        return get(id,shop,admin);
    }

    @Transactional
    public Map<String,Object> inactivate(UUID id,long version,UUID shop,boolean admin) {
        get(id,shop,admin);
        int changed=jdbc.update("UPDATE vouchers SET status='INACTIVE',version=version+1,updated_at=NOW(6) WHERE id=? AND version=?",
                UuidBinary.encode(id),version);
        if (changed!=1) throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.CONFLICT);
        return Map.of("voucher_id",id.toString(),"status","INACTIVE");
    }

    public Map<String,Object> get(UUID id,UUID shop,boolean admin) {
        List<Map<String,Object>> rows=jdbc.query("SELECT * FROM vouchers WHERE id=?",(rs,n)->row(rs),UuidBinary.encode(id));
        if (rows.size()!=1) throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.NOT_FOUND);
        Map<String,Object> row=rows.getFirst();
        if (admin ? "SHOP".equals(row.get("scope")) : !"SHOP".equals(row.get("scope")) || !shop.toString().equals(row.get("shop_id")))
            throw error("CHECKOUT_FORBIDDEN",HttpStatus.FORBIDDEN);
        return row;
    }

    public List<Map<String,Object>> listManaged(UUID shop,boolean admin,String status,String code,String scope,int page,int size) {
        return listManagedPage(shop,admin,status,code,scope,page,size).data();
    }

    public ManagedPage listManagedPage(UUID shop,boolean admin,String status,String code,String scope,int page,int size) {
        if (page<1 || size<1 || size>100) throw error("CHECKOUT_INVALID_INPUT",HttpStatus.BAD_REQUEST);
        if (status!=null && !List.of("DRAFT","ACTIVE","INACTIVE","EXPIRED","ARCHIVED").contains(status))
            throw error("CHECKOUT_INVALID_INPUT",HttpStatus.BAD_REQUEST);
        if (scope!=null && !(admin ? List.of("PLATFORM","FREESHIP").contains(scope) : "SHOP".equals(scope)))
            throw error("CHECKOUT_INVALID_INPUT",HttpStatus.BAD_REQUEST);
        StringBuilder where=new StringBuilder();
        List<Object> args=new ArrayList<>();
        if (admin) where.append("scope IN ('PLATFORM','FREESHIP')");
        else { where.append("scope='SHOP' AND shop_id=?"); args.add(UuidBinary.encode(shop)); }
        if ("ACTIVE".equals(status)) { where.append(" AND status='ACTIVE' AND expires_at>NOW(6)"); }
        else if ("EXPIRED".equals(status)) { where.append(" AND (status='EXPIRED' OR (status='ACTIVE' AND expires_at<=NOW(6)))"); }
        else if (status!=null) { where.append(" AND status=?"); args.add(status); }
        if (code!=null && !code.isBlank()) { where.append(" AND code=?"); args.add(code.trim().toUpperCase(Locale.ROOT)); }
        if (scope!=null) { where.append(" AND scope=?"); args.add(scope); }
        Integer totalBox=jdbc.queryForObject("SELECT COUNT(*) FROM vouchers WHERE "+where,Integer.class,args.toArray());
        int total=totalBox==null?0:totalBox;
        List<Object> pageArgs=new ArrayList<>(args);
        pageArgs.add(size); pageArgs.add(Math.multiplyExact(page-1,size));
        List<Map<String,Object>> rows=jdbc.query("SELECT * FROM vouchers WHERE "+where+" ORDER BY created_at DESC,id LIMIT ? OFFSET ?",
                (rs,n)->row(rs),pageArgs.toArray());
        Map<String,Object> extra=new LinkedHashMap<>();
        if (admin) {
            Integer activeCount=jdbc.queryForObject("SELECT COUNT(*) FROM vouchers WHERE scope IN ('PLATFORM','FREESHIP') AND status='ACTIVE' AND expires_at>NOW(6)",Integer.class);
            Integer freeshipCount=jdbc.queryForObject("SELECT COUNT(*) FROM vouchers WHERE scope='FREESHIP' AND status='ACTIVE' AND expires_at>NOW(6)",Integer.class);
            Long totalRedemptions=jdbc.queryForObject("SELECT COALESCE(SUM(used_count),0) FROM vouchers WHERE scope IN ('PLATFORM','FREESHIP')",Long.class);
            Long reservedCount=jdbc.queryForObject("SELECT COUNT(*) FROM voucher_redemptions WHERE scope IN ('PLATFORM','FREESHIP') AND status='HELD'",Long.class);
            Long redeemedCount=jdbc.queryForObject("SELECT COUNT(*) FROM voucher_redemptions WHERE scope IN ('PLATFORM','FREESHIP') AND status='REDEEMED'",Long.class);
            Long releasedCount=jdbc.queryForObject("SELECT COUNT(*) FROM voucher_redemptions WHERE scope IN ('PLATFORM','FREESHIP') AND status='RELEASED'",Long.class);
            extra.put("active_count",activeCount==null?0:activeCount);
            extra.put("freeship_count",freeshipCount==null?0:freeshipCount);
            extra.put("total_redemptions",totalRedemptions==null?0L:totalRedemptions);
            extra.put("reserved_count",reservedCount==null?0L:reservedCount);
            extra.put("redeemed_count",redeemedCount==null?0L:redeemedCount);
            extra.put("released_count",releasedCount==null?0L:releasedCount);
        }
        return new ManagedPage(rows,total,extra);
    }

    static Map<String,Object> row(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String,Object> row=new LinkedHashMap<>();
        row.put("voucher_id",UuidBinary.decode(rs.getBytes("id")).toString());
        row.put("code",rs.getString("code")); row.put("scope",rs.getString("scope"));
        byte[] shop=rs.getBytes("shop_id"); row.put("shop_id",shop==null?null:UuidBinary.decode(shop).toString());
        row.put("title",rs.getString("title")); row.put("discount_type",rs.getString("discount_type"));
        row.put("value",rs.getLong("value")); row.put("max_discount_amount",rs.getObject("max_discount_amount"));
        Instant expiresAt=rs.getTimestamp("expires_at").toInstant();
        String dbStatus=rs.getString("status");
        Object limitObj=rs.getObject("usage_limit");
        int usedCount=rs.getInt("used_count");
        row.put("min_order",rs.getLong("min_order")); row.put("usage_limit",limitObj);
        row.put("used_count",usedCount);
        row.put("remaining_usage",limitObj==null?null:Math.max(0,((Number)limitObj).intValue()-usedCount));
        row.put("starts_at",rs.getTimestamp("starts_at").toInstant().toString());
        row.put("expires_at",expiresAt.toString());
        row.put("status",dbStatus);
        row.put("effective_status","ACTIVE".equals(dbStatus) && !expiresAt.isAfter(Instant.now())?"EXPIRED":dbStatus);
        row.put("version",rs.getLong("version"));
        return row;
    }

    private static Input parse(Map<String,Object> body,UUID shop,boolean admin) {
        if (body==null || body.keySet().stream().anyMatch(k->!List.of("code","scope","shop_id","title","discount_type","value","max_discount_amount","min_order","usage_limit","starts_at","expires_at","version").contains(k)))
            throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST);
        if (body.containsKey("shop_id") || !admin && body.containsKey("scope")) throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST);
        String scope=admin?string(body,"scope"):"SHOP";
        if (admin && !scope.equals("PLATFORM") && !scope.equals("FREESHIP")) throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST);
        String type=string(body,"discount_type");
        if (scope.equals("FREESHIP") ? !type.equals("PERCENT")&&!type.equals("FREESHIP") : !type.equals("PERCENT")&&!type.equals("FIXED"))
            throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST);
        String code=string(body,"code").trim().toUpperCase(Locale.ROOT);
        if (code.isEmpty() || code.length()>32) throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST);
        long value=number(body,"value",1,type.equals("PERCENT")?100:Long.MAX_VALUE);
        long minimum=number(body,"min_order",0,Long.MAX_VALUE);
        Long max=body.get("max_discount_amount")==null?null:number(body,"max_discount_amount",1,Long.MAX_VALUE);
        if (!type.equals("PERCENT") && max!=null) throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST);
        Integer limit=body.get("usage_limit")==null?null:Math.toIntExact(number(body,"usage_limit",1,Integer.MAX_VALUE));
        String title=body.get("title")==null?null:string(body,"title");
        if (title!=null && title.length()>128) throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST);
        Instant starts,expires;
        try { starts=Instant.parse(string(body,"starts_at")); expires=Instant.parse(string(body,"expires_at")); }
        catch (RuntimeException e) { throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST); }
        if (!starts.isBefore(expires)) throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST);
        return new Input(code,scope,type,title,value,max,minimum,limit,starts,expires);
    }
    private static String string(Map<String,Object> body,String field) {
        if (!(body.get(field) instanceof String s) || s.isBlank()) throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST);
        return s;
    }
    private static long number(Map<String,Object> body,String field,long min,long max) {
        if (!(body.get(field) instanceof Number n)) throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST);
        long value;
        try { value=new java.math.BigDecimal(n.toString()).longValueExact(); }
        catch (ArithmeticException e) { throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST); }
        if (value<min || value>max) throw error("CHECKOUT_VOUCHER_INVALID",HttpStatus.BAD_REQUEST);
        return value;
    }
    private static CheckoutException error(String code,HttpStatus status) { return new CheckoutException(code,status,code); }
    public record ManagedPage(List<Map<String,Object>> data,int total,Map<String,Object> extraMeta) {}
    private record Input(String code,String scope,String type,String title,long value,Long max,long minimum,Integer limit,Instant starts,Instant expires) {}
}
