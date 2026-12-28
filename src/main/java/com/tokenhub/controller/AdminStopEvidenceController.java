package com.tokenhub.controller;

import com.tokenhub.billing.StopEvidence;
import com.tokenhub.common.AuthContext;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/reconciliation")
@RequiredArgsConstructor
public class AdminStopEvidenceController {
    private final StopEvidence evidence;

    @PostMapping("/stop-usage")
    public StopEvidence.Result usage(@RequestBody @Valid StopEvidence.Detail item) {
        return evidence.submit(item, AuthContext.currentUserId());
    }

    @PostMapping("/isolated-stop-total")
    public StopEvidence.Result total(@RequestBody @Valid StopEvidence.Isolated bill) {
        return evidence.isolated(bill, AuthContext.currentUserId());
    }
}
