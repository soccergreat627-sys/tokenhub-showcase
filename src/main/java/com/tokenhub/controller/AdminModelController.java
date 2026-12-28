package com.tokenhub.controller;

import com.tokenhub.entity.LlmModel;
import com.tokenhub.config.DemoMode;
import com.tokenhub.entity.ModelPricing;
import com.tokenhub.entity.ModelRoute;
import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.service.ModelCatalogService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/models")
@RequiredArgsConstructor
public class AdminModelController {

    private final ModelCatalogService catalog;
    private final DemoMode mode;

    public record CreateModelRequest(@NotBlank @Size(max = 64) String name, @NotNull @Min(1) Integer maxOutputTokens) {}
    public record UpdateStatusRequest(@NotBlank @Pattern(regexp = "ACTIVE|DISABLED") String status) {}
    /** 后两个是进价，可以不填。 */
    public record CreateRouteRequest(@NotNull Long providerId, @NotBlank @Size(max = 64) String upstreamModel, Integer priority,
                                     @Pattern(regexp = "^\\d{1,12}(\\.\\d{1,6})?$") String costInputPerMillion,
                                     @Pattern(regexp = "^\\d{1,12}(\\.\\d{1,6})?$") String costOutputPerMillion) {}
    /** 价格是字符串，正则限 6 位小数：第一道检查。 */
    public record CreatePricingRequest(@NotBlank @Pattern(regexp = "^\\d{1,12}(\\.\\d{1,6})?$") String inputPerMillion,
                                       @NotBlank @Pattern(regexp = "^\\d{1,12}(\\.\\d{1,6})?$") String outputPerMillion) {}

    public record PricingResponse(Long id, Long modelId, String inputPerMillion, String outputPerMillion, OffsetDateTime effectiveFrom) {
        static PricingResponse from(ModelPricing p) {
            return new PricingResponse(p.getId(), p.getModelId(), p.getInputPerMillion().toPlainString(),
                    p.getOutputPerMillion().toPlainString(),
                    p.getEffectiveFrom() == null ? null : p.getEffectiveFrom().atOffset(ZoneOffset.UTC));
        }
    }
    public record RouteResponse(Long id, Long modelId, Long providerId, String providerName, String upstreamModel, Integer priority, String status,
                                String costInputPerMillion, String costOutputPerMillion, String providerStatus,
                                boolean available, boolean supportsStreaming) {
        static RouteResponse from(ModelRoute r, UpstreamProvider provider, ModelCatalogService catalog) {
            String providerStatus = provider == null ? "MISSING" : provider.getStatus();
            boolean available = catalog.available(r, provider, false);
            return new RouteResponse(r.getId(), r.getModelId(), r.getProviderId(), provider == null ? "?" : provider.getName(),
                    r.getUpstreamModel(), r.getPriority(), r.getStatus(),
                    r.getCostInputPerMillion()==null ? null : r.getCostInputPerMillion().toPlainString(),
                    r.getCostOutputPerMillion()==null ? null : r.getCostOutputPerMillion().toPlainString(),
                    providerStatus, available, available && catalog.available(r, provider, true));
        }
    }
    public record ModelResponse(Long id, String name, Integer maxOutputTokens, String status, PricingResponse pricing,
                                List<RouteResponse> routes, boolean available, int availableRouteCount,
                                boolean supportsStreaming, boolean localSimulation) {
        static ModelResponse from(LlmModel model, ModelPricing price, List<ModelRoute> routes,
                                  Map<Long, UpstreamProvider> providers, ModelCatalogService catalog) {
            var rows = routes.stream().map(r -> RouteResponse.from(r, providers.get(r.getProviderId()), catalog)).toList();
            int count = (int) rows.stream().filter(RouteResponse::available).count();
            boolean available = "ACTIVE".equals(model.getStatus()) && price != null && count > 0;
            return new ModelResponse(model.getId(), model.getName(), model.getMaxOutputTokens(), model.getStatus(),
                    price == null ? null : PricingResponse.from(price), rows, available, count,
                    available && rows.stream().anyMatch(RouteResponse::supportsStreaming),
                    !routes.isEmpty() && routes.stream().allMatch(r -> {
                        var provider = providers.get(r.getProviderId());
                        return provider != null && DemoMode.simulated(provider.getBaseUrl());
                    }));
        }
    }

    @PostMapping
    public ResponseEntity<ModelResponse> create(@Valid @RequestBody CreateModelRequest req) {
        LlmModel m = catalog.createModel(req.name(), req.maxOutputTokens());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ModelResponse.from(m, null, List.of(), Map.of(), catalog));
    }

    /** 每个模型带当前价和路由；上游名字查一次表做成 map，避免 N+1。 */
    @GetMapping
    @Transactional(readOnly = true)
    public List<ModelResponse> list(@RequestParam(defaultValue = "false") boolean includeFixtures) {
        var providers = catalog.providerSummaries();
        var prices=catalog.pricesByModel();
        var grouped=catalog.routesByModel();
        return catalog.listModels().stream().filter(m -> includeFixtures || !mode.fixtureModel(m.getName()))
                .map(m -> ModelResponse.from(m, prices.get(m.getId()),
                grouped.getOrDefault(m.getId(),List.of()), providers, catalog)).toList();
    }

    private ModelResponse describe(LlmModel model) {
        return ModelResponse.from(model, catalog.currentPricingOrNull(model.getId()),
                catalog.routesOf(model.getId()), catalog.providerSummaries(), catalog);
    }

    @PatchMapping("/{modelId}/status")
    @Transactional
    public ModelResponse changeStatus(@PathVariable long modelId, @Valid @RequestBody UpdateStatusRequest req) {
        return describe(catalog.changeModelStatus(modelId, req.status()));
    }

    @PatchMapping("/{modelId}/routes/{routeId}/status")
    @Transactional
    public ModelResponse changeRouteStatus(@PathVariable long modelId, @PathVariable long routeId,
                                           @Valid @RequestBody UpdateStatusRequest req) {
        return describe(catalog.changeRouteStatus(modelId, routeId, req.status()));
    }

    @PostMapping("/{modelId}/routes")
    public ResponseEntity<RouteResponse> addRoute(@PathVariable Long modelId, @Valid @RequestBody CreateRouteRequest req) {
        ModelRoute route = catalog.addRoute(modelId, req.providerId(), req.upstreamModel(), req.priority(),
                decimalOrNull(req.costInputPerMillion()), decimalOrNull(req.costOutputPerMillion()));
        return ResponseEntity.status(HttpStatus.CREATED).body(RouteResponse.from(route,
                catalog.providerSummaries().get(route.getProviderId()), catalog));
    }

    @PostMapping("/{modelId}/pricing")
    public ResponseEntity<PricingResponse> addPricing(@PathVariable Long modelId, @Valid @RequestBody CreatePricingRequest req) {
        ModelPricing pricing = catalog.addPricing(modelId, new BigDecimal(req.inputPerMillion()), new BigDecimal(req.outputPerMillion()));
        return ResponseEntity.status(HttpStatus.CREATED).body(PricingResponse.from(pricing));
    }

    private static BigDecimal decimalOrNull(String s) {
        return s == null ? null : new BigDecimal(s);
    }
}
