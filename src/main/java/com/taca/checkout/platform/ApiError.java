package com.taca.checkout.platform;

import java.util.Map;

public record ApiError(String code, String message, Map<String, Object> details, String trace_id) {}
