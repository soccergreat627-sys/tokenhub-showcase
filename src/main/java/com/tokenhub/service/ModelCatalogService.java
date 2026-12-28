package com.tokenhub.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.tokenhub.common.AuthContext;
import com.tokenhub.common.BizException;
import com.tokenhub.common.Principal;
import com.tokenhub.config.DemoMode;
import com.tokenhub.entity.LlmModel;
import com.tokenhub.entity.ModelPricing;
import com.tokenhub.entity.ModelRoute;
import com.tokenhub.entity.UpstreamProvider;
import com.tokenhub.mapper.LlmModelMapper;
import com.tokenhub.mapper.ModelPricingMapper;
import com.tokenhub.mapper.ModelRouteMapper;
import com.tokenhub.mapper.UpstreamProviderMapper;
import com.tokenhub.redis.ProviderCooldown;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

/** 模型目录：成员那边查"叫什么、什么价"，管理员这边配上游、模型、路由、价格。 */
@Service
@RequiredArgsConstructor
public class ModelCatalogService {

    private final LlmModelMapper modelMapper;
    private final ModelPricingMapper pricingMapper;
    private final ModelRouteMapper routeMapper;
    private final UpstreamProviderMapper providerMapper;
    private final ProviderCooldown cooldown;
    private final ProviderSecrets secrets;
    private final DemoMode mode;
    private final com.tokenhub.upstream.ProcurementLimits limits;

    // ---------- 成员侧：调用时用 ----------

    /** 上架中的模型；没有 → 404。下架的模型对成员来说等于不存在。 */
    public LlmModel findActiveByName(String name) {
        LlmModel model = modelMapper.selectOne(new LambdaQueryWrapper<LlmModel>()
                .eq(LlmModel::getName, name)
                .eq(LlmModel::getStatus, "ACTIVE"));
        if (model == null) {
            throw BizException.notFound("MODEL_NOT_FOUND", "model not found: " + name);
        }
        return model;
    }

    /** 当前价：已生效的价格版本里最新的一条；一条都没有 → 404，没定价的模型不能卖。 */
    public ModelPricing currentPricing(Long modelId) {
        ModelPricing pricing = currentPricingOrNull(modelId);
        if (pricing == null) {
            throw BizException.notFound("MODEL_NOT_PRICED", "model has no price yet");
        }
        return pricing;
    }

    public ModelPricing currentPricingOrNull(Long modelId) {
        return pricingMapper.selectOne(new LambdaQueryWrapper<ModelPricing>()
                .eq(ModelPricing::getModelId, modelId)
                .apply("effective_from <= now(3)")
                .orderByDesc(ModelPricing::getEffectiveFrom)
                .orderByDesc(ModelPricing::getId)
                .last("LIMIT 1"));
    }

    /** 可售模型至少有一个启用中的路由与上游，且已有当前生效的价格。 */
    public List<LlmModel> listSellable() {
        return List.copyOf(visibleModels());
    }

    private List<LlmModelMapper.CatalogEntry> visibleModels() {
        return modelMapper.available(limits.enabled(), mode.localOnly()).stream()
                .filter(m -> !mode.fixtureModel(m.getName())).toList();
    }

    public record AvailableModel(Long id, String name, int maxOutputTokens,
                                 boolean supportsStreaming, boolean localSimulation) {}

    public boolean available(ModelRoute route, UpstreamProvider provider, boolean streaming) {
        return provider != null && "ACTIVE".equals(provider.getStatus()) && "ACTIVE".equals(route.getStatus())
                && mode.permits(provider.getBaseUrl())
                && (!streaming || !"UNSUPPORTED".equals(provider.getCancellationMode()))
                && limits.eligible(new com.tokenhub.upstream.RouteSelector.Selected(route,provider), streaming);
    }

    public List<AvailableModel> listAvailable() {
        return visibleModels().stream().map(m -> new AvailableModel(m.getId(), m.getName(),
                m.getMaxOutputTokens(), m.isSupportsStreaming(), m.isLocalSimulation())).toList();
    }

    /** 管理端只需名称、状态与流式策略，不把上游密钥装入展示用快照。 */
    public java.util.Map<Long,UpstreamProvider> providerSummaries() {
        return providerMapper.selectList(new LambdaQueryWrapper<UpstreamProvider>()
                        .select(UpstreamProvider::getId, UpstreamProvider::getName, UpstreamProvider::getStatus,
                                UpstreamProvider::getCancellationMode, UpstreamProvider::getBaseUrl))
                .stream().collect(java.util.stream.Collectors.toMap(UpstreamProvider::getId,p->p));
    }

    @Transactional
    public LlmModel changeModelStatus(long modelId, String status) {
        validateStatus(status);
        modelMapper.setStatus(modelId, status);
        return requireModel(modelId);
    }

    @Transactional
    public LlmModel changeRouteStatus(long modelId, long routeId, String status) {
        validateStatus(status);
        LlmModel model = requireModel(modelId);
        if (routeMapper.setStatus(modelId, routeId, status) == 0) {
            ModelRoute existing = routeMapper.selectById(routeId);
            if (existing == null || !existing.getModelId().equals(modelId)) {
                throw BizException.notFound("ROUTE_NOT_FOUND", "找不到该模型的路由");
            }
        }
        return model;
    }

    private static void validateStatus(String status) {
        if (!"ACTIVE".equals(status) && !"DISABLED".equals(status))
            throw BizException.badRequest("INVALID_STATUS", "状态必须为 ACTIVE 或 DISABLED");
    }

    public java.util.Map<Long,ModelPricing> pricesByModel() {
        return pricingMapper.latest().stream().collect(java.util.stream.Collectors.toMap(ModelPricing::getModelId,p->p));
    }

    public java.util.Map<Long,List<ModelRoute>> routesByModel() {
        return routeMapper.selectList(new LambdaQueryWrapper<ModelRoute>()
            .orderByAsc(ModelRoute::getPriority).orderByAsc(ModelRoute::getId))
            .stream().collect(java.util.stream.Collectors.groupingBy(ModelRoute::getModelId));
    }

    // ---------- 管理员侧：配置 ----------

    @Transactional
    public UpstreamProvider createProvider(String name, String baseUrl, String apiKey) {
        try {
            var url=java.net.URI.create(baseUrl);
            if(url.getHost()==null || url.getUserInfo()!=null || url.getQuery()!=null || url.getFragment()!=null ||
               url.getPort()>65535 || url.getPort()==0 || !java.util.Set.of("http","https").contains(url.getScheme()))
                throw new IllegalArgumentException();
        } catch (IllegalArgumentException ex) {
            throw BizException.badRequest("BAD_PROVIDER_URL","请填写有效的 HTTP 或 HTTPS 上游地址");
        }
        UpstreamProvider provider = new UpstreamProvider();
        provider.setName(name);
        provider.setBaseUrl(baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl);
        mode.checkProvider(provider.getBaseUrl(), apiKey);
        provider.setApiKey(secrets.seal(apiKey));
        provider.setStatus("ACTIVE");
        try {
            providerMapper.insert(provider);
        } catch (DuplicateKeyException e) {
            throw BizException.conflict("PROVIDER_EXISTS", "provider name already exists: " + name);
        }
        return providerMapper.selectById(provider.getId());
    }

    @Transactional
    public UpstreamProvider setStreamPolicy(long id, String cancellation, String meter) {
        UpstreamProvider provider = providerMapper.selectById(id);
        if (provider == null) throw BizException.notFound("PROVIDER_NOT_FOUND", "找不到上游");
        if ("MOCK_UTF8".equals(meter) && !DemoMode.simulated(provider.getBaseUrl())) {
            throw BizException.badRequest("BAD_METER", "演示计量规则仅限本机模拟上游");
        }
        providerMapper.setStreamPolicy(id, cancellation, meter);
        return providerMapper.selectById(id);
    }

    public List<UpstreamProvider> listProviders() {
        return providerMapper.selectList(new LambdaQueryWrapper<UpstreamProvider>()
                .select(UpstreamProvider::getId, UpstreamProvider::getName, UpstreamProvider::getBaseUrl,
                        UpstreamProvider::getStatus, UpstreamProvider::getInputMeter, UpstreamProvider::getCancellationMode,
                        UpstreamProvider::getCreatedAt)
                .orderByAsc(UpstreamProvider::getId));
    }

    @Transactional
    public LlmModel createModel(String name, int maxOutputTokens) {
        LlmModel model = new LlmModel();
        model.setName(name);
        model.setMaxOutputTokens(maxOutputTokens);
        model.setStatus("ACTIVE");
        try {
            modelMapper.insert(model);
        } catch (DuplicateKeyException e) {
            throw BizException.conflict("MODEL_EXISTS", "model name already exists: " + name);
        }
        return modelMapper.selectById(model.getId());
    }

    public List<LlmModel> listModels() {
        return modelMapper.selectList(new LambdaQueryWrapper<LlmModel>().orderByAsc(LlmModel::getId));
    }

    /** 启用或禁用一家上游。禁用以后，选路时会跳过它。 */
    public UpstreamProvider changeProviderStatus(Long providerId, String status) {
        UpstreamProvider provider = providerMapper.selectById(providerId);
        if (provider == null) {
            throw BizException.notFound("PROVIDER_NOT_FOUND", "provider not found: " + providerId);
        }
        providerMapper.setStatus(providerId,status);
        if ("ACTIVE".equals(status)) {
            cooldown.clear(providerId);                                    // 重新启用，从头开始算
        }
        return providerMapper.selectById(providerId);
    }

    @Transactional
    public ModelRoute addRoute(Long modelId, Long providerId, String upstreamModel, Integer priority) {
        return addRoute(modelId, providerId, upstreamModel, priority, null, null);
    }

    /** 后两个是进价，可以不填；不填就算不出这条路的平台成本。 */
    @Transactional
    public ModelRoute addRoute(Long modelId, Long providerId, String upstreamModel, Integer priority,
                               BigDecimal costInputPerMillion, BigDecimal costOutputPerMillion) {
        // Serialize concurrent first routes so two admins cannot create a mixed failover chain.
        if (modelMapper.lockForRoutes(modelId) == null)
            throw BizException.notFound("MODEL_NOT_FOUND", "model not found: " + modelId);
        UpstreamProvider provider = providerMapper.selectById(providerId);
        if (provider == null) {
            throw BizException.notFound("PROVIDER_NOT_FOUND", "provider not found: " + providerId);
        }
        mode.checkProvider(provider.getBaseUrl(), null);
        boolean simulated = DemoMode.simulated(provider.getBaseUrl());
        if (routeMapper.providerUrls(modelId).stream().anyMatch(url -> simulated != DemoMode.simulated(url)))
            throw BizException.badRequest("MIXED_ROUTES", "同一个模型不能混用本地模拟和真实渠道");
        if ((costInputPerMillion == null) != (costOutputPerMillion == null))
            throw BizException.badRequest("INCOMPLETE_COST", "采购输入价与输出价需要同时填写或同时留空");
        if (costInputPerMillion != null && (invalidPrice(costInputPerMillion) || invalidPrice(costOutputPerMillion)))
            throw BizException.badRequest("INVALID_COST", "采购价必须非负，整数最多 12 位，小数最多 6 位");
        ModelRoute route = new ModelRoute();
        route.setModelId(modelId);
        route.setProviderId(providerId);
        route.setUpstreamModel(upstreamModel);
        route.setPriority(priority == null ? 100 : priority);
        route.setCostInputPerMillion(costInputPerMillion);
        route.setCostOutputPerMillion(costOutputPerMillion);
        route.setStatus("ACTIVE");
        try {
            routeMapper.insert(route);
        } catch (DuplicateKeyException e) {
            throw BizException.conflict("ROUTE_EXISTS", "this model already has a route to that provider");
        }
        return routeMapper.selectById(route.getId());
    }

    public List<ModelRoute> routesOf(Long modelId) {
        return routeMapper.selectList(new LambdaQueryWrapper<ModelRoute>()
                .eq(ModelRoute::getModelId, modelId)
                .orderByAsc(ModelRoute::getPriority)
                .orderByAsc(ModelRoute::getId));
    }

    private static boolean invalidPrice(BigDecimal price) {
        return price == null || price.signum() < 0 || price.stripTrailingZeros().scale() > 6
                || price.compareTo(BigDecimal.TEN.pow(12)) >= 0;
    }

    /** 调价 = 插一个新版本。价格最多 6 位小数（方案 7.5），这里是最后一道检查，接口层的正则是第一道。 */
    @Transactional
    public ModelPricing addPricing(Long modelId, BigDecimal inputPerMillion, BigDecimal outputPerMillion) {
        requireModel(modelId);
        if (invalidPrice(inputPerMillion) || invalidPrice(outputPerMillion)) {
            throw BizException.badRequest("INVALID_PRICE", "prices must be >= 0 with at most 6 decimals");
        }
        Principal operator = AuthContext.current();
        ModelPricing pricing = new ModelPricing();
        pricing.setModelId(modelId);
        pricing.setInputPerMillion(inputPerMillion);
        pricing.setOutputPerMillion(outputPerMillion);
        pricing.setCreatedBy(operator == null ? null : operator.userId());
        pricingMapper.insert(pricing);
        return pricingMapper.selectById(pricing.getId());
    }

    private LlmModel requireModel(Long modelId) {
        var model = modelMapper.selectById(modelId);
        if (model == null) {
            throw BizException.notFound("MODEL_NOT_FOUND", "model not found: " + modelId);
        }
        return model;
    }
}
