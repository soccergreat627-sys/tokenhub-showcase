package com.tokenhub.controller;

import com.tokenhub.service.ReconciliationService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 对不上也回 200：接口本身没出错，结论在 ok 里。 */
@RestController
@RequestMapping("/api/admin/reconciliation")
@RequiredArgsConstructor
public class AdminReconciliationController {

    private final ReconciliationService reconciliation;

    @GetMapping
    public ReconciliationService.Report run(@RequestParam(required = false) Long userId) {
        return reconciliation.run(userId);
    }
}
