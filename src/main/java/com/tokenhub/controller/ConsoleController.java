package com.tokenhub.controller;

import com.tokenhub.common.AuthContext;
import com.tokenhub.common.BizException;
import com.tokenhub.config.DemoMode;
import com.tokenhub.service.ApiKeyService;
import com.tokenhub.service.ProviderSecrets;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequiredArgsConstructor
public class ConsoleController {
    private final JdbcTemplate db;
    private final ApiKeyService keys;
    private final ProviderSecrets secrets;
    private final DemoMode mode;
    private final com.tokenhub.stream.StreamStops stops;

    private final com.tokenhub.service.UsageHistory usage;

    @PostMapping("/api/me/requests/{rid}/stop")
    public Map<String,Object> stop(@PathVariable String rid) {
        return stops.requestStatus(rid, AuthContext.currentUserId());
    }

    public record StopRef(@NotBlank @Pattern(regexp="[a-f0-9-]{36}") String ref) {}

    @PostMapping("/api/me/requests/stop-pending")
    public Map<String,Object> stopPending(@Valid @RequestBody StopRef body) {
        long user = AuthContext.currentUserId();
        String rid = stops.byReference(body.ref(), user);
        if (rid == null) return Map.of("accepted", false);
        var response = new java.util.HashMap<>(stops.requestStatus(rid, user));
        response.put("rid", rid);
        return response;
    }

    @GetMapping("/api/admin/overview")
    @Transactional(readOnly=true)
    public Map<String,Object> overview() {
        var query = new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(db);
        Map<String,Object> params = new HashMap<>();
        String daily = " from requests r where r.created_at>=now(3)-interval 24 hour and not " + mode.archiveSql(params);
        params.put("localOnly", mode.localOnly());
        params.put("fixtureUser", DemoMode.TEST_USER);
        params.put("fixtureModels", DemoMode.FIXTURE_MODELS);
        params.put("fixtureProviders", DemoMode.FIXTURE_PROVIDERS);
        var totals=query.queryForMap("""
            select count(*) requests,coalesce(sum(state='SUCCEEDED' and (state_reason is null or state_reason in ('NO_USAGE','OUTPUT_LIMIT','NO_USAGE_LIMIT'))),0) completed,
                   coalesce(sum(state='SUCCEEDED'),0) succeeded,
                   coalesce(sum(state='FAILED'),0) failed,coalesce(sum(is_stream),0) streams,
                   coalesce(sum(usage_source='ESTIMATED'),0) estimated,
                   (select count(*) from users where status='ACTIVE' and (not :localOnly or username<>:fixtureUser)) users,
                   (select count(*) from providers where status='ACTIVE' and (not :localOnly or name not in (:fixtureProviders))) providers,
                   (select count(*) from models where status='ACTIVE' and (not :localOnly or name not in (:fixtureModels))) models,
                   (select count(*) from pack_orders where credited_at is null) pending,
                   (select count(*) from gateway_instances where expires_at>now(3)) leased
            """ + daily, params);
        totals.put("hours",query.queryForList("""
            select timestampdiff(hour,created_at,now(3)) ago,count(*) total,sum(state='FAILED') failed
            """ + daily + " group by ago", params));
        totals.put("recent",query.queryForList("""
            select r.request_id rid,m.name model,r.state,r.state_reason reason,r.delivered_tokens delivered,r.usage_source source,r.is_stream stream,
                concat(date_format(r.settle_by,'%Y-%m-%dT%H:%i:%s.'),left(date_format(r.settle_by,'%f'),3),'Z') settleBy,
                timestampdiff(microsecond,r.created_at,r.finished_at) div 1000 ms
            from requests r left join models m on m.id=r.model_id where not
            """ + mode.archiveSql(params) + " order by r.id desc limit 6", params));
        return totals;
    }

    // Compatibility for SDKs consuming the old list. The console uses the paginated endpoints.
    @GetMapping("/api/me/requests")
    public List<Map<String,Object>> history(@RequestParam(defaultValue = "false") boolean includeFixtures) {
        return usage.mine(AuthContext.currentUserId(), includeFixtures
                ? Map.of("size","50","scope","all") : Map.of("size","50")).items();
    }

    @GetMapping("/api/me/usage")
    public com.tokenhub.service.UsageHistory.Page myUsage(@RequestParam Map<String,String> filters) {
        return usage.mine(AuthContext.currentUserId(),filters);
    }

    @GetMapping("/api/admin/usage")
    public com.tokenhub.service.UsageHistory.Page allUsage(@RequestParam Map<String,String> filters) {
        return usage.admin(filters);
    }

    @GetMapping("/api/me/requests/{rid}")
    public Map<String,Object> receipt(@PathVariable String rid) {
        return usage.receipt(AuthContext.currentUserId(),rid);
    }

    public record KeyPolicy(@NotNull Boolean required) {}

    @PutMapping("/api/admin/users/{user}/keys/{key}/idempotency")
    public void policy(@PathVariable long user,@PathVariable long key,@Valid @RequestBody KeyPolicy body) {
        if(db.update("update api_keys set require_idempotency=? where user_id=? and id=?",body.required(),user,key)!=1)
            throw BizException.notFound("KEY_NOT_FOUND","没有这把密钥");
    }

    @DeleteMapping("/api/admin/users/{user}/keys/{key}")
    public void revoke(@PathVariable long user,@PathVariable long key) {
        keys.revoke(user, key);
    }

    public record Replacement(@NotBlank @Size(max=255) String apiKey) {
        @Override public String toString() { return "Replacement[redacted]"; }
    }

    @PutMapping("/api/admin/providers/{id}/secret")
    public void rotate(@PathVariable long id,@Valid @RequestBody Replacement body) {
        var urls = db.queryForList("select base_url from providers where id=?", String.class, id);
        if (urls.isEmpty()) throw BizException.notFound("PROVIDER_NOT_FOUND","没有此上游");
        mode.checkProvider(urls.getFirst(), body.apiKey());
        if(db.update("update providers set api_key=?,generation=generation+1 where id=?",secrets.seal(body.apiKey()),id)!=1)
            throw BizException.notFound("PROVIDER_NOT_FOUND","没有此上游");
    }

    // Opt-in. Keep the original database untouched until a persistent master key is configured.
    @PostMapping("/api/admin/providers/encrypt-legacy")
    @Transactional
    public Map<String,Integer> migrate() {
        var rows=db.queryForList("""
            select id,api_key from providers
            where api_key is not null and trim(api_key)<>'' and binary api_key not like 'enc:v1:%'
            for update
            """);
        for(var row:rows)
            db.update("update providers set api_key=?,generation=generation+1 where id=?",
                secrets.seal((String)row.get("api_key")),row.get("id"));
        return Map.of("migrated",rows.size());
    }
}
