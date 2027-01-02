package com.taca.checkout.integration;

import com.taca.checkout.platform.CheckoutException;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Shared envelope, token, timeout and tracing rules for internal service calls. */
public final class UpstreamHttp {
    private static final Logger log=LoggerFactory.getLogger(UpstreamHttp.class);
    private static final tools.jackson.databind.ObjectMapper JSON = new tools.jackson.databind.ObjectMapper();
    private final RestClient http;
    private final String baseUrl, token;
    private final boolean publicGet;
    public UpstreamHttp(String baseUrl,String token) {
        this(baseUrl,token,false);
    }
    public UpstreamHttp(String baseUrl,String token,boolean publicGet) {
        SimpleClientHttpRequestFactory factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2)); factory.setReadTimeout(Duration.ofSeconds(4));
        this.http=RestClient.builder().requestFactory(factory).build();
        this.baseUrl=baseUrl.replaceAll("/+$",""); this.token=token; this.publicGet=publicGet;
    }
    public Map<String,Object> get(String path,String requestId,String traceparent) { return map(call("GET",path,null,null,requestId,traceparent)); }
    public Map<String,Object> post(String path,Object body,String key,String requestId,String traceparent) { return map(call("POST",path,body,key,requestId,traceparent)); }
    public java.util.List<?> getList(String path,String requestId,String traceparent) {
        Object data=call("GET",path,null,null,requestId,traceparent);
        if (!(data instanceof java.util.List<?> list)) throw unavailable();
        return list;
    }
    private static Map<String,Object> map(Object data) {
        if (!(data instanceof Map<?,?> value)) throw unavailable();
        @SuppressWarnings("unchecked") Map<String,Object> mapped=(Map<String,Object>)value;
        return mapped;
    }
    private Object call(String method,String path,Object body,String key,String requestId,String traceparent) {
        if (token.isBlank() && !(publicGet && method.equals("GET"))) {
            log.warn("Internal dependency token missing: upstream={}",upstreamAuthority());
            throw unavailable();
        }
        try {
            long remaining=DependencyBudget.remainingMillis();
            RestClient client=http;
            if (remaining<6000) {
                SimpleClientHttpRequestFactory factory=new SimpleClientHttpRequestFactory();
                factory.setConnectTimeout(Duration.ofMillis(Math.min(2000,remaining/2)));
                factory.setReadTimeout(Duration.ofMillis(Math.min(4000,remaining-remaining/2)));
                client=RestClient.builder().requestFactory(factory).build();
            }
            RestClient.RequestBodySpec request=client.method(org.springframework.http.HttpMethod.valueOf(method))
                    .uri(URI.create(baseUrl+path));
            if (!token.isBlank()) request.header("X-Internal-Service-Token",token);
            if (requestId!=null && requestId.matches("[A-Za-z0-9._:-]{1,64}")) request.header("X-Request-ID",requestId);
            if (com.taca.checkout.platform.RequestContextFilter.validTrace(traceparent)) request.header("traceparent",traceparent);
            if (key!=null) request.header("Idempotency-Key",key);
            if (body!=null) request.body(body);
            Map<?,?> envelope=request.retrieve().body(Map.class);
            if (envelope==null || !envelope.containsKey("data")) {
                log.warn("Invalid dependency response envelope: upstream={}",upstreamAuthority());
                throw unavailable();
            }
            return envelope.get("data");
        } catch (RestClientResponseException e) {
            int status=e.getStatusCode().value();
            if (status==400 || status==404 || status==409) {
                String code=status==400?"UPSTREAM_INVALID_INPUT":status==404?"UPSTREAM_NOT_FOUND":"UPSTREAM_CONFLICT";
                Map<String,Object> details=Map.of();
                try {
                    var errorNode=JSON.readTree(e.getResponseBodyAsString()).path("error");
                    var value=errorNode.path("code");
                    if (value.isString() && value.asString().matches("[A-Z][A-Z0-9_]{0,79}")) code=value.asString();
                    var detailsNode=errorNode.path("details");
                    if (detailsNode.isObject()) {
                        @SuppressWarnings("unchecked")
                        Map<String,Object> parsed=JSON.treeToValue(detailsNode,Map.class);
                        if (parsed!=null && !parsed.isEmpty()) details=parsed;
                    }
                } catch (RuntimeException ignored) { /* An upstream may return a non-JSON error. */ }
                throw new UpstreamFailure(status,code,details);
            }
            log.warn("Dependency HTTP failure: upstream={}, status={}",upstreamAuthority(),status);
            throw unavailable();
        } catch (UpstreamFailure | CheckoutException e) { throw e; }
        catch (RuntimeException e) {
            log.warn("Dependency transport failure: upstream={}, type={}",upstreamAuthority(),e.getClass().getSimpleName());
            throw unavailable();
        }
    }
    private String upstreamAuthority() {
        try {
            URI uri=URI.create(baseUrl);
            return uri.getHost()==null?"invalid":uri.getHost()+(uri.getPort()<0?"":":"+uri.getPort());
        } catch (IllegalArgumentException e) { return "invalid"; }
    }
    private static CheckoutException unavailable() { return new CheckoutException("CHECKOUT_DEPENDENCY_UNAVAILABLE",HttpStatus.SERVICE_UNAVAILABLE,"Dependency unavailable"); }
    public static final class UpstreamFailure extends RuntimeException {
        private final int status;
        private final String code;
        private final Map<String,Object> details;
        public UpstreamFailure(int status,String code) { this(status,code,Map.of()); }
        public UpstreamFailure(int status,String code,Map<String,Object> details) {
            super(code);
            this.status=status;
            this.code=code;
            this.details=details==null?Map.of():Map.copyOf(details);
        }
        public int status() { return status; }
        public String code() { return code; }
        public Map<String,Object> details() { return details; }
    }
}
