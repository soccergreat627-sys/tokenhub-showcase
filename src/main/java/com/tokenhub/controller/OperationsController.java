package com.tokenhub.controller;

import com.tokenhub.job.RecoveryJob;
import jakarta.validation.Valid;
import com.tokenhub.service.SupplierAccounting;
import com.tokenhub.common.AuthContext;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class OperationsController {
    private final JdbcTemplate db;
    private final ObjectProvider<RecoveryJob> job;

    private final com.tokenhub.upstream.ProcurementLimits procurement;
    private final com.tokenhub.config.DemoMode demo;

    @GetMapping("/procurement")
    public Map<String,Object> procurement(@RequestParam(defaultValue = "false") boolean includeFixtures) {
        return procurement.status(demo.localOnly() && !includeFixtures
                ? com.tokenhub.config.DemoMode.FIXTURE_PROVIDERS : Set.of());
    }

    @GetMapping("/recovery")
    public Map<String,Object> status() {
        var status=db.queryForMap("""
            select count(*) recovered,
                count(case when state='FAILED' then 1 end) released,
                count(case when state='SUCCEEDED' then 1 end) charged,
                count(case when usage_source='ESTIMATED' then 1 end) estimated
            from requests where state_reason='RECOVERED'
            """);
        status.put("enabled",job.getIfAvailable()!=null);
        return status;
    }

    @PostMapping("/recovery/run")
    public Map<String,Object> sweep() {
        job.ifAvailable(RecoveryJob::sweep);
        return status();
    }

    private final SupplierAccounting accounting;

    @GetMapping("/margins")
    public Map<String,Object> margins(@RequestParam(required=false) Long userId) {
        return accounting.margins(userId);
    }

    @PostMapping("/reconciliation/provider-costs")
    public SupplierAccounting.Preview compare(@Valid @RequestBody SupplierAccounting.Batch batch) {
        return accounting.compare(batch);
    }

    @PostMapping("/reconciliation/provider-costs/confirm")
    public SupplierAccounting.Preview confirm(@Valid @RequestBody SupplierAccounting.Batch batch) {
        return accounting.record(batch, AuthContext.currentUserId());
    }
}
