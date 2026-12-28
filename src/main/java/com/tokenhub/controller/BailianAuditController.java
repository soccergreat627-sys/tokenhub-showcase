package com.tokenhub.controller;

import com.tokenhub.billing.BailianAudit;
import com.tokenhub.billing.StopEvidence;
import com.tokenhub.common.AuthContext;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.util.List;

@RestController
@RequestMapping("/api/admin/reconciliation")
@RequiredArgsConstructor
public class BailianAuditController {
    private final BailianAudit audits;

    @GetMapping("/bailian-pending")
    public List<BailianAudit.Pending> pending(@RequestParam long providerId) {
        return audits.pending(providerId);
    }

    @PostMapping("/bailian-audit")
    public StopEvidence.Result submit(@RequestBody JsonNode record) {
        return audits.submit(record,AuthContext.currentUserId());
    }
}
