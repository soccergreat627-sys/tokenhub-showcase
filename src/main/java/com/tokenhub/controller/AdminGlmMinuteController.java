package com.tokenhub.controller;

import com.tokenhub.billing.GlmMinute;
import com.tokenhub.common.AuthContext;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/reconciliation/glm-minute")
@RequiredArgsConstructor
public class AdminGlmMinuteController {
    private final GlmMinute minutes;

    @PostMapping
    public GlmMinute.Report submit(@RequestBody @Valid GlmMinute.Bill bill) {
        return minutes.submit(bill,AuthContext.currentUserId());
    }

    @GetMapping
    public GlmMinute.Report read(@RequestParam long providerId,@RequestParam long minuteEpoch) {
        return minutes.report(providerId,minuteEpoch);
    }
}
