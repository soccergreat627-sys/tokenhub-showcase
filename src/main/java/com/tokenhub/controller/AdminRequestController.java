package com.tokenhub.controller;

import com.tokenhub.service.RequestQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 请求记录：列表和详情，只查不改。 */
@RestController
@RequestMapping("/api/admin/requests")
@RequiredArgsConstructor
public class AdminRequestController {

    private final RequestQueryService queries;

    @GetMapping
    public RequestQueryService.Page list(@RequestParam(required = false) String state,
                                         @RequestParam(required = false) Long cursor,
                                         @RequestParam(defaultValue = "50") int size,
                                         @RequestParam(defaultValue = "false") boolean includeFixtures) {
        return queries.list(state == null || state.isBlank() ? null : state, cursor, Math.clamp(size, 1, 100), includeFixtures);
    }

    @GetMapping("/{requestId}")
    public RequestQueryService.Detail detail(@PathVariable String requestId) {
        return queries.detail(requestId);
    }
}
