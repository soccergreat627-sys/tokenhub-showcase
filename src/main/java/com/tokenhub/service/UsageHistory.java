package com.tokenhub.service;

import com.tokenhub.common.BizException;
import com.tokenhub.config.DemoMode;
import com.tokenhub.entity.RequestTicket;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** All summaries, exports and rows use the same owner scope and the same charge ledger entry. */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class UsageHistory {
    private final NamedParameterJdbcTemplate db;
    private final DemoMode demo;

    @Autowired
    public UsageHistory(JdbcTemplate jdbc, DemoMode demo) {
        this.db = new NamedParameterJdbcTemplate(jdbc);
        this.demo = demo;
    }

    UsageHistory(JdbcTemplate jdbc, Set<String> archived) {
        this(jdbc, new DemoMode(false, archived));
    }

    public record Page(List<Map<String,Object>> items, Map<String,Object> summary, String nextCursor) {}

    // Joining every upstream attempt would count retries as several customer charges.
    private static final String FROM = """
         from requests r
         join users u on u.id=r.user_id
         left join api_keys k on k.id=r.api_key_id and k.user_id=r.user_id
         left join models m on m.id=r.model_id
         left join wallet_ledger l on l.idem_key=concat('charge:',r.request_id)
              and l.entry_type='CHARGE' and l.user_id=r.user_id
         left join stop_settlements ss on ss.request_id=r.request_id
             and r.estimate_rule in ('STOP_STATEMENT','STOP_TOTAL')
         left join upstream_attempts a on r.usage_source='REPORTED' and a.id=(
             select max(x.id) from upstream_attempts x
             where x.request_id=r.request_id and x.state='COMPLETED')
        """;
    // A stop may have a supplier receipt without a COMPLETED attempt. Only a verified
    // total is available for STOP_TOTAL. Never infer the split from on-screen text.
    private static final String INPUT = """
        case when r.state='SUCCEEDED' then case
            when r.estimate_rule='STOP_TOTAL' then null
            when r.usage_source='ESTIMATED' then coalesce(r.billed_input_tokens,r.est_prompt_tokens)
            when r.estimate_rule in ('STOP_RECEIPT','STOP_STATEMENT') then r.billed_input_tokens
            else a.prompt_tokens end end
        """;
    private static final String OUTPUT = """
        case when r.state='SUCCEEDED' then case
            when r.estimate_rule='STOP_TOTAL' then null
            when r.usage_source='ESTIMATED' then coalesce(r.billed_output_tokens,r.delivered_tokens)
            when r.estimate_rule in ('STOP_RECEIPT','STOP_STATEMENT') then r.billed_output_tokens
            else a.completion_tokens end end
        """;
    private static final String COLUMNS = """
        r.request_id rid,m.name model,k.name keyName,r.state,r.state_reason reason,r.usage_source source,
        r.is_stream stream,r.delivered_tokens delivered,r.estimate_rule estimateRule,r.billed_output_tokens billedOutput,
        ss.total_tokens totalOnlyTokens,ss.audit_cached cachedTokens,
        cast(ss.cached_input_price as char) cachedPrice,date_format(r.settle_by,'%Y-%m-%dT%H:%i:%s.%fZ') settleBy,
        cast(-l.amount as char) charged,cast(r.hold_amount as char) holdAmount,
        date_format(r.created_at,'%Y-%m-%d %H:%i:%s') created,
        timestampdiff(microsecond,r.created_at,r.finished_at) div 1000 ms,
        timestampdiff(microsecond,r.created_at,r.first_content_at) div 1000 firstMs,
        """ + INPUT + " inputTokens," + OUTPUT + " outputTokens ";
    private static final String STAT = """
        select count(*) total,
          count(case when r.state='SUCCEEDED' and l.id is not null then 1 end) settled,
          count(case when r.state='FAILED' and l.id is null then 1 end) free,
          count(case when r.state in ('RESERVED','IN_FLIGHT') then 1 end) pending,
          count(case when r.state='IN_FLIGHT' and r.state_reason='AWAITING_USAGE' then 1 end) awaitingUsage,
          count(case when r.usage_source='ESTIMATED' then 1 end) estimated,
          coalesce(sum(ss.total_tokens),0) totalOnlyTokens,
          cast(coalesce(sum(-l.amount),0) as char) charged,
          coalesce(sum(%s),0) inputTokens,coalesce(sum(%s),0) outputTokens,
          count(case when %s then 1 end) archived
        """;

    private static final Map<String,String> KEYWORDS = Map.ofEntries(
        Map.entry("未扣款", "r.state='FAILED' and l.id is null"),
        Map.entry("已结算", "r.state='SUCCEEDED' and l.id is not null"),
        Map.entry("待结算", "r.state in ('RESERVED','IN_FLIGHT')"),
        Map.entry("待核账", "r.state='IN_FLIGHT' and r.state_reason='AWAITING_USAGE'"),
        Map.entry("仅总量", "r.estimate_rule='STOP_TOTAL'"),
        Map.entry("逐笔账单", "r.estimate_rule='STOP_STATEMENT'"),
        Map.entry("本地估算", "r.usage_source='ESTIMATED' and coalesce(r.estimate_rule,'')<>'STOP_TOTAL'"),
        Map.entry("上游报告", "r.usage_source='REPORTED'"),
        Map.entry("主动停止", "(r.state in ('SUCCEEDED','FAILED') and r.state_reason='CLIENT_STOP') or (r.state='IN_FLIGHT' and r.state_reason='AWAITING_USAGE')"),
        Map.entry("客户端断开", "r.state_reason='CLIENT_GONE'"),
        Map.entry("回答中断", "r.state_reason='UPSTREAM_BROKEN' or (r.state='FAILED' and r.delivered_tokens>0 and r.state_reason not in ('CLIENT_STOP','CLIENT_GONE','RECOVERED','UPSTREAM_STALLED','UPSTREAM_TIMEOUT'))"),
        Map.entry("响应超时", "r.state_reason in ('UPSTREAM_STALLED','UPSTREAM_TIMEOUT')"),
        Map.entry("达到输出上限", "r.state_reason in ('OUTPUT_LIMIT','NO_USAGE_LIMIT')"),
        Map.entry("中断后恢复", "r.state_reason='RECOVERED'"),
        Map.entry("正常结束", "r.state='SUCCEEDED' and (r.state_reason is null or r.state_reason='NO_USAGE')"),
        Map.entry("调用失败", "r.state='FAILED' and coalesce(r.delivered_tokens,0)=0 and coalesce(r.state_reason,'') not in ('CLIENT_STOP','CLIENT_GONE','RECOVERED','UPSTREAM_STALLED','UPSTREAM_TIMEOUT','UPSTREAM_BROKEN')"),
        Map.entry("已预留", "r.state='RESERVED' and r.state_reason is null"),
        Map.entry("生成中", "r.state='IN_FLIGHT' and coalesce(r.state_reason,'') not in ('STOPPING','CLIENT_STOP','AWAITING_USAGE')"),
        Map.entry("停止中", "r.state in ('RESERVED','IN_FLIGHT') and r.state_reason in ('STOPPING','CLIENT_STOP')")
    );

    /** Admin request lists already have the scoped tickets. Only totals require an extra lookup. */
    Map<String,Integer> totalOnlyTokens(List<RequestTicket> tickets) {
        var ids = tickets.stream().filter(t -> "STOP_TOTAL".equals(t.getEstimateRule()))
                .map(RequestTicket::getRequestId).toList();
        if (ids.isEmpty()) return Map.of();
        Map<String,Integer> result = new HashMap<>();
        db.query("select request_id,total_tokens from stop_settlements where request_id in (:ids)",
                Map.of("ids", ids), row -> {
                    result.put(row.getString(1), row.getObject(2, Integer.class));
                });
        return result;
    }

    public Page mine(long userId, Map<String,String> filters) {
        return query(userId, filters);
    }

    /** Use the same archive predicate as the detail list, inside the report snapshot. */
    public long archivedCount(Long userId) {
        if (!demo.localOnly() && demo.archived().isEmpty()) return 0;
        Map<String, Object> args = new HashMap<>();
        String sql = "select count(*) from requests r where " + demo.archiveSql(args);
        if (userId != null) {
            sql += " and r.user_id = :userId";
            args.put("userId", userId);
        }
        return db.queryForObject(sql, args, Long.class);
    }

    public Page admin(Map<String,String> filters) {
        return query(null, filters);
    }

    private Page query(Long owner, Map<String,String> filters) {
        Map<String,Object> args = new HashMap<>();
        StringBuilder where = new StringBuilder(" where 1=1 ");
        boolean admin = owner == null;
        if (!admin) {
            where.append(" and r.user_id=:owner");
            args.put("owner", owner);
        }
        for (String param : filters.keySet()) {
            if (!Set.of("q","state","billing","source","mode","from","until","scope","cursor","size","export","model","key").contains(param)
                    && !(admin && "username".equals(param))) throw invalid("不支持的筛选条件");
        }
        String archive = demo.archiveSql(args);
        String scope = option(filters, "scope", demo.localOnly() ? "normal" : "all", "normal", "archive", "all");
        if (!scope.equals("all")) where.append(scope.equals("normal") ? " and not (" : " and (").append(archive).append(")");
        String state = option(filters,"state","","RESERVED","IN_FLIGHT","SUCCEEDED","FAILED");
        if (!state.isEmpty()) {
            where.append(" and r.state=:state");
            args.put("state",state);
        }
        String billing = option(filters,"billing","","已结算","未扣款","待结算","待核账","需核对");
        if ("需核对".equals(billing)) where.append(" and ((r.state='SUCCEEDED')<>(l.id is not null))");
        else if (!billing.isEmpty()) where.append(" and (").append(KEYWORDS.get(billing)).append(")");
        String source = option(filters,"source","","REPORTED","ESTIMATED");
        if (!source.isEmpty()) {
            where.append(" and r.usage_source=:source");
            args.put("source",source);
        }
        String mode = option(filters,"mode","","stream","once");
        if (!mode.isEmpty()) where.append("stream".equals(mode) ? " and r.is_stream=1" : " and r.is_stream=0");
        exact(filters,where,args,"model","m.name");
        exact(filters,where,args,"key","k.name");
        if (admin) exact(filters,where,args,"username","u.username");
        String q = text(filters,"q");
        if (!q.isEmpty()) {
            // LOCATE treats % and _ literally. All column names and SQL predicates are local constants.
            where.append(" and (locate(:q,r.request_id)>0 or locate(:q,m.name)>0 or locate(:q,k.name)>0")
                 .append(" or locate(:q,r.state)>0 or locate(:q,r.state_reason)>0 or locate(:q,r.usage_source)>0");
            if (admin) where.append(" or locate(:q,u.username)>0");
            if (KEYWORDS.containsKey(q)) where.append(" or (").append(KEYWORDS.get(q)).append(")");
            where.append(")");
            args.put("q",q);
        }
        LocalDateTime from = instant(filters, "from"), until = instant(filters, "until");
        if (from != null && until != null && !from.isBefore(until)) throw invalid("起始时间须早于结束时间");
        if (from != null) { where.append(" and r.created_at>=:start"); args.put("start",from); }
        if (until != null) { where.append(" and r.created_at<:end"); args.put("end",until); }

        boolean export = option(filters, "export", "false", "true").equals("true");
        String cursor = text(filters,"cursor");
        if (!cursor.isEmpty() && (export || !cursor.matches("[0-9A-Z]{26}"))) throw invalid("无效的翻页位置");
        int size;
        try { size = Integer.parseInt(filters.getOrDefault("size", "20")); }
        catch (NumberFormatException e) { throw invalid("无效的每页条数"); }
        if (size < 1 || size > 100) throw invalid("每页 1 到 100 条");
        Map<String,Object> summary=db.queryForMap(STAT.formatted(INPUT,OUTPUT,archive)+FROM+where,args);
        if (export) {
            if (((Number)summary.get("total")).longValue()>1000) throw invalid("最多导出 1000 条，请缩小时间范围");
            size=1000;
        }
        if (!cursor.isEmpty()) {
            where.append(" and r.id < (select c.id from requests c where c.request_id=:cursor")
                 .append(admin ? ")" : " and c.user_id=:owner)");
            args.put("cursor",cursor);
        }
        args.put("limit", size+1);
        String columns = admin ? COLUMNS + ",u.username,(select count(*) from upstream_attempts t where t.request_id=r.request_id) attempts " : COLUMNS;
        var rows=db.queryForList("select "+columns+", if("+archive+",1,0) fixture "+FROM+where+" order by r.id desc limit :limit",args);
        String next = null;
        if (rows.size()>size) {
            rows.removeLast();
            next=(String)rows.getLast().get("rid");
        }
        rows.forEach(UsageHistory::markFixture);
        return new Page(rows,summary,next);
    }

    public Map<String,Object> receipt(long owner,String rid) {
        Map<String,Object> args = new HashMap<>();
        args.put("rid", rid);
        args.put("owner", owner);
        var rows=db.queryForList("select " + COLUMNS + ", if(" + demo.archiveSql(args) + ",1,0) fixture " + """
              ,cast(w.balance as char) balance,cast(w.reserved as char) reserved,
               cast(w.balance-w.reserved as char) available,
               cast(p.input_per_million as char) inputPrice,cast(p.output_per_million as char) outputPrice,
               r.max_output_tokens outputLimit, trace.attempt_id attemptId, trace.attempt_no attemptNo,
               date_format(trace.started_at,'%Y-%m-%dT%H:%i:%s.%fZ') attemptStarted,
               date_format(r.created_at,'%Y-%m-%dT%H:%i:%s.%fZ') reservedAt,
               date_format(r.stop_at,'%Y-%m-%dT%H:%i:%s.%fZ') stoppedAt,
               date_format(r.finished_at,'%Y-%m-%dT%H:%i:%s.%fZ') closedAt,
               case when r.state='FAILED' and l.id is null then cast(r.hold_amount as char)
                    when r.state='SUCCEEDED' and l.id is not null then cast(r.hold_amount+l.amount as char)
               end releasedAmount
            """+FROM+"""
              left join upstream_attempts trace on trace.id=(select x.id from upstream_attempts x
                where x.request_id=r.request_id order by x.attempt_no desc limit 1)
              join user_wallets w on w.user_id=r.user_id
              left join model_pricing p on p.id=r.pricing_id and p.model_id=r.model_id
             where r.request_id=:rid and r.user_id=:owner
            """,args);
        if (rows.isEmpty()) throw BizException.notFound("REQUEST_NOT_FOUND","没有这张请求单");
        var row=rows.getFirst();
        markFixture(row);
        return row;
    }

    private static void markFixture(Map<String,Object> row) {
        row.put("testRun", ((Number) row.remove("fixture")).intValue() != 0);
    }

    private static BizException invalid(String message) {
        return BizException.badRequest("INVALID_USAGE_QUERY",message);
    }

    private static String text(Map<String,String> filters,String field) {
        String value=filters.getOrDefault(field,"").strip();
        if (value.length()>128) throw invalid("筛选值过长");
        return value;
    }

    private static String option(Map<String,String> filters,String name,String fallback,String... options) {
        String value=filters.getOrDefault(name,fallback);
        if (!value.equals(fallback) && !Arrays.asList(options).contains(value)) throw invalid("无效的筛选值 "+name);
        return value;
    }

    private static void exact(Map<String,String> filters,StringBuilder where,Map<String,Object> args,String name,String column) {
        String value=text(filters,name);
        if (!value.isEmpty()) {
            where.append(" and ").append(column).append("=:").append(name);
            args.put(name,value);
        }
    }

    private static LocalDateTime instant(Map<String,String> filters,String field) {
        if (!filters.containsKey(field)) return null;
        try {
            var time=LocalDateTime.ofInstant(Instant.parse(text(filters,field)), ZoneOffset.UTC);
            if (time.getYear()<1000 || time.getYear()>9999) throw invalid("时间超出范围");
            return time;
        } catch (DateTimeException e) { throw invalid("请使用带时区的时间"); }
    }
}
