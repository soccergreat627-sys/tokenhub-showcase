package com.tokenhub.service;

import com.tokenhub.common.BizException;
import com.tokenhub.config.DemoMode;
import com.tokenhub.entity.*;
import com.tokenhub.upstream.RouteSelector.Selected;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/** Hot path. Keep current prices and credentials in MySQL. No stale local configuration cache. */
@Service
@RequiredArgsConstructor
public class InvocationCatalog {
    private final JdbcTemplate db;
    private final DemoMode mode;

    public record Quote(Long modelId,int maxOutputTokens,ModelPricing price,boolean requiresIdempotency) {}

    public Quote quote(String name,long key,long user) {
        return quote(name,key,user,null);
    }

    /** SDK 身份缓存只提供主键。查价时核对提交的密钥摘要，控制台的密钥由服务端按会话成员选取。 */
    public Quote quote(String name,long key,long user,String credentialHash) {
        var quotes=db.query("""
            select m.id,m.name model_name,u.username,m.max_output_tokens,p.id price_id,p.input_per_million,p.output_per_million,
                   k.require_idempotency,k.key_hash,k.status key_status,k.expires_at<=now(3) expired,u.status user_status
            from api_keys k join users u on u.id=k.user_id
            left join models m on m.name=? and m.status='ACTIVE'
            left join model_pricing p on p.id=(
                select id from model_pricing where model_id=m.id and effective_from<=now(3)
                order by effective_from desc,id desc limit 1)
            where k.id=? and k.user_id=? and binary u.role='MEMBER'
            """,(r,i)->{
                if(!"ACTIVE".equals(r.getString("key_status")) || r.getBoolean("expired")
                    || !"ACTIVE".equals(r.getString("user_status"))
                    || (credentialHash!=null && !credentialHash.equals(r.getString("key_hash"))))
                    throw BizException.unauthorized("UNAUTHORIZED","credential disabled");
                if(r.getObject("id")==null || (mode.fixtureModel(r.getString("model_name"))
                        && !mode.fixtureUser(r.getString("username"))))
                    throw BizException.notFound("MODEL_NOT_FOUND","model not found: "+name);
                if(r.getObject("price_id")==null)
                    throw BizException.notFound("MODEL_NOT_PRICED","model has no price yet");
                ModelPricing price=new ModelPricing();
                price.setId(r.getLong("price_id"));
                price.setModelId(r.getLong("id"));
                price.setInputPerMillion(r.getBigDecimal("input_per_million"));
                price.setOutputPerMillion(r.getBigDecimal("output_per_million"));
                return new Quote(price.getModelId(),r.getInt("max_output_tokens"),price,r.getBoolean("require_idempotency"));
            },name,key,user);
        if(quotes.isEmpty()) throw BizException.unauthorized("UNAUTHORIZED","credential disabled");
        return quotes.getFirst();
    }

    public List<Selected> routes(long modelId) {
        var routes = db.query("""
            select r.*,p.name,p.base_url,p.api_key,p.generation,p.cancellation_mode,p.input_meter
            from model_routes r join providers p on p.id=r.provider_id
            where r.model_id=? and r.status='ACTIVE' and p.status='ACTIVE'
            order by r.priority,r.id
            """,(rs,i)->{
                ModelRoute route=new ModelRoute();
                route.setId(rs.getLong("id"));
                route.setModelId(modelId);
                route.setPriority(rs.getInt("priority"));
                route.setProviderId(rs.getLong("provider_id"));
                route.setStatus("ACTIVE");
                route.setUpstreamModel(rs.getString("upstream_model"));
                route.setCostInputPerMillion(rs.getBigDecimal("cost_input_per_million"));
                route.setCostOutputPerMillion(rs.getBigDecimal("cost_output_per_million"));
                UpstreamProvider provider=new UpstreamProvider();
                provider.setId(route.getProviderId());
                provider.setStatus("ACTIVE");
                provider.setBaseUrl(rs.getString("base_url"));
                if (!DemoMode.simulated(provider.getBaseUrl()) && mode.permits(provider.getBaseUrl()))
                    provider.setApiKey(rs.getString("api_key"));
                provider.setName(rs.getString("name"));
                provider.setGeneration(rs.getLong("generation"));
                provider.setCancellationMode(rs.getString("cancellation_mode"));
                provider.setInputMeter(rs.getString("input_meter"));
                return new Selected(route,provider);
            },modelId);
        // Legacy volumes may predate the admin checks. Reject the entire route set before selection.
        if (!routes.isEmpty()) {
            boolean simulated = DemoMode.simulated(routes.getFirst().provider().getBaseUrl());
            for (Selected selected : routes) {
                String url = selected.provider().getBaseUrl();
                if (!mode.permits(url) || simulated != DemoMode.simulated(url)) return List.of();
            }
        }
        return routes;
    }
}
