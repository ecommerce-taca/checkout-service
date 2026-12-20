package com.taca.checkout.preview;

import com.taca.checkout.platform.CheckoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class QuoteTokenService {
    private static final Base64.Encoder ENCODER=Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER=Base64.getUrlDecoder();
    private final ObjectMapper json=new ObjectMapper();
    private final Map<String,byte[]> keys;
    private final String currentId;
    private final Clock clock;

    @Autowired
    public QuoteTokenService(@Value("${checkout.quote.key-id:v1}") String currentId,
            @Value("${checkout.quote.key-base64:}") String currentKey,
            @Value("${checkout.quote.previous-key-id:}") String previousId,
            @Value("${checkout.quote.previous-key-base64:}") String previousKey) {
        this(currentId,currentKey,previousId,previousKey,Clock.systemUTC());
    }

    QuoteTokenService(String currentId,String currentKey,String previousId,String previousKey,Clock clock) {
        this.currentId=currentId; this.clock=clock;
        Map<String,byte[]> configured=new TreeMap<>();
        if (!currentKey.isBlank()) configured.put(validId(currentId),key(currentKey));
        if (!previousId.isBlank() || !previousKey.isBlank()) {
            if (previousId.equals(currentId) || previousId.isBlank() || previousKey.isBlank())
                throw new IllegalArgumentException("Invalid previous quote key");
            configured.put(validId(previousId),key(previousKey));
        }
        keys=Map.copyOf(configured);
    }

    public Issued issue(UUID buyer,Map<String,Object> snapshot,Instant quoteExpiry) {
        byte[] key=keys.get(currentId);
        if (key==null) throw unavailable();
        Instant expires=clock.instant().plusSeconds(300);
        if (quoteExpiry!=null && quoteExpiry.isBefore(expires)) expires=quoteExpiry;
        expires=Instant.ofEpochSecond(expires.getEpochSecond());
        if (!expires.isAfter(clock.instant())) throw unavailable();
        String commitment=encode(mac(key,commitmentInput(buyer,snapshot)));
        String payload=encode(json.writeValueAsBytes(Map.of("exp",expires.getEpochSecond(),"commitment",commitment)));
        String unsigned=currentId+"."+payload;
        return new Issued(unsigned+"."+encode(mac(key,"checkout-token-v1\n"+unsigned)),expires);
    }

    /** Called by place after reloading and recalculating the current snapshot. */
    public void verify(String token,UUID buyer,Map<String,Object> snapshot) {
        try {
            if (token==null || token.length()>2048 || buyer==null) throw changed();
            String[] parts=token.split("\\.",-1);
            if (parts.length!=3) throw changed();
            byte[] key=keys.get(parts[0]);
            if (key==null || !MessageDigest.isEqual(mac(key,"checkout-token-v1\n"+parts[0]+"."+parts[1]),DECODER.decode(parts[2])))
                throw changed();
            var payload=json.readTree(DECODER.decode(parts[1]));
            long expiry=payload.path("exp").asLong();
            if (expiry<=clock.instant().getEpochSecond() || !payload.path("commitment").isString()
                    || !MessageDigest.isEqual(mac(key,commitmentInput(buyer,snapshot)),DECODER.decode(payload.path("commitment").asString())))
                throw changed();
        } catch (RuntimeException e) { throw changed(); }
    }

    private String commitmentInput(UUID buyer,Map<String,Object> snapshot) {
        return "checkout-snapshot-v1\n"+buyer+"\n"+json.writeValueAsString(canonical(snapshot));
    }
    private static Object canonical(Object value) {
        if (value instanceof Map<?,?> map) {
            Map<String,Object> result=new TreeMap<>();
            map.forEach((k,v)->result.put((String)k,canonical(v)));
            return result;
        }
        if (value instanceof List<?> list) return list.stream().map(QuoteTokenService::canonical).toList();
        return value;
    }
    private static byte[] mac(byte[] key,String input) {
        try {
            Mac mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key,"HmacSHA256"));
            return mac.doFinal(input.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
    private static byte[] key(String value) {
        byte[] bytes=Base64.getDecoder().decode(value);
        if (bytes.length<32) throw new IllegalArgumentException("Quote key must contain at least 32 bytes");
        return bytes;
    }
    private static String validId(String value) {
        if (!value.matches("[A-Za-z0-9_-]{1,32}")) throw new IllegalArgumentException("Invalid quote key ID");
        return value;
    }
    private static String encode(byte[] bytes) { return ENCODER.encodeToString(bytes); }
    private static CheckoutException changed() {
        return new CheckoutException("CHECKOUT_PRICE_CHANGED",HttpStatus.CONFLICT,"Quote expired or changed");
    }
    private static CheckoutException unavailable() {
        return new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Quote signing unavailable");
    }
    public record Issued(String token,Instant expiresAt) {}
}
