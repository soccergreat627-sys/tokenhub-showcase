package com.tokenhub.job;

import com.tokenhub.service.ReconciliationService;
import com.tokenhub.service.ReconciliationService.Check;
import com.tokenhub.service.ReconciliationService.Report;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/** 每小时自动对一次账。平的记一行就算了；不平按错误记，写明是哪几条，去控制台「对账与恢复」看是哪张单。 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "tokenhub.jobs", matchIfMissing = true)
public class ReconciliationJob {

    private final ReconciliationService reconciliation;

    @Scheduled(cron = "0 5 * * * *")                                          // 每小时的第 5 分钟
    public void everyHour() {
        Report report = reconciliation.run(null);
        if (report.ok()) {
            log.info("the books match: {}", report.totals());
            return;
        }
        List<String> broken = report.checks().stream().filter(c -> c.level().equals("MUST") && !c.ok()).map(Check::code).toList();
        log.error("THE BOOKS DO NOT MATCH: {}", broken);
    }
}
