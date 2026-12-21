package com.taca.checkout.recovery;

import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

/** Protected by the internal service token filter. */
@RestController
@RequestMapping("/api/v1/internal/recovery")
public class RecoveryController {
    private final RecoveryStore recovery;
    private final OutboxWorker outbox;
    public RecoveryController(RecoveryStore recovery,OutboxWorker outbox) { this.recovery=recovery; this.outbox=outbox; }
    @PostMapping("/groups/{id}/replay")
    public Map<String,Object> group(@PathVariable UUID id) { return Map.of("data",Map.of("group_id",id,"queued",recovery.replay(id))); }
    @PostMapping("/outbox/{id}/replay")
    public Map<String,Object> event(@PathVariable UUID id) { return Map.of("data",Map.of("event_id",id,"queued",outbox.replay(id))); }
}
