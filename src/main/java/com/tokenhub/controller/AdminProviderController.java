package com.tokenhub.controller;

import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.config.DemoMode;
import com.tokenhub.redis.ProviderCooldown;
import com.tokenhub.service.ModelCatalogService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

@RestController
@RequestMapping("/api/admin/providers")
@RequiredArgsConstructor
public class AdminProviderController {

    private final ModelCatalogService catalog;
    private final ProviderCooldown cooldown;
    private final DemoMode mode;

    public record CreateProviderRequest(@NotBlank @Size(max = 64) String name,
                                        @NotBlank @Size(max = 255) @Pattern(regexp="https?://[^\\s?#@]+") String baseUrl,
                                        @Size(max = 255) String apiKey) {
        @Override public String toString() { return "CreateProviderRequest[redacted]"; }
    }

    public record UpdateStatusRequest(@NotBlank @Pattern(regexp = "ACTIVE|DISABLED") String status) {}

    /** 永远不带 apiKey。 */
    public record ProviderResponse(Long id, String name, String baseUrl, String status, long coolingSeconds, String cancellationMode, String inputMeter, OffsetDateTime createdAt, boolean localSimulation) {
        static ProviderResponse from(UpstreamProvider p, long coolingSeconds) {
            return new ProviderResponse(p.getId(), p.getName(), p.getBaseUrl(), p.getStatus(), coolingSeconds, p.getCancellationMode(), p.getInputMeter(),
                    p.getCreatedAt() == null ? null : p.getCreatedAt().atOffset(ZoneOffset.UTC),
                    DemoMode.simulated(p.getBaseUrl()));
        }
    }

    @PostMapping
    public ResponseEntity<ProviderResponse> create(@Valid @RequestBody CreateProviderRequest req) {
        UpstreamProvider created = catalog.createProvider(req.name(), req.baseUrl(), req.apiKey());
        return ResponseEntity.status(HttpStatus.CREATED).body(ProviderResponse.from(created, 0));
    }

    @PatchMapping("/{id}/status")
    public ProviderResponse changeStatus(@PathVariable Long id, @Valid @RequestBody UpdateStatusRequest req) {
        return ProviderResponse.from(catalog.changeProviderStatus(id, req.status()), cooldown.secondsLeft(id));
    }

    public record StreamPolicy(
            @NotBlank @Pattern(regexp="UNVERIFIED|DISCONNECT|UNSUPPORTED") String cancellationMode,
            @NotBlank @Pattern(regexp="CONSERVATIVE|MOCK_UTF8") String inputMeter) {}

    @PatchMapping("/{id}/stream-policy")
    public ProviderResponse policy(@PathVariable Long id, @Valid @RequestBody StreamPolicy policy) {
        return ProviderResponse.from(catalog.setStreamPolicy(id, policy.cancellationMode(), policy.inputMeter()),
                cooldown.secondsLeft(id));
    }

    @GetMapping
    public List<ProviderResponse> list(@RequestParam(defaultValue = "false") boolean includeFixtures) {
        return catalog.listProviders().stream().filter(p -> includeFixtures || !mode.fixtureProvider(p.getName()))
                .map(p -> ProviderResponse.from(p, cooldown.secondsLeft(p.getId()))).toList();
    }
}
