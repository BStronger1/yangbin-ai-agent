package com.yangbin.yangbinaiagent.inference;

import com.yangbin.yangbinaiagent.security.UserContext;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class InferenceController {
    private final InferenceSlaService service;
    public InferenceController(InferenceSlaService service) { this.service = service; }

    @GetMapping("/ai/inference/sla")
    public ResponseEntity<InferenceSlaService.Snapshot> sla() {
        String owner;
        try { owner = UserContext.current().id(); }
        catch (IllegalStateException missing) { throw new ResponseStatusException(HttpStatus.UNAUTHORIZED); }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.snapshot(owner));
    }
}
