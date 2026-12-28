package com.tokenhub.stream;

import com.tokenhub.common.BizException;
import com.tokenhub.common.Principal;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.springframework.transaction.support.TransactionTemplate;

/** Immutable answer pages. Kafka can wake a reader but cannot create content, bills or orders. */
@Service
public class ReplayStore {
    static final int MAX_EVENTS = 32768;
    static final int MAX_BYTES = 4 * 1024 * 1024;
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final ReplayHints hints;
    private final ReplayReadCache hot = new ReplayReadCache();
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    public ReplayStore(JdbcTemplate db, ObjectMapper json, ReplayHints hints, TransactionTemplate transactions,
                       @Value("${PROVIDER_MASTER_KEY:}") String master) throws GeneralSecurityException {
        this.db = db;
        this.transactions = transactions;
        this.json = json;
        this.hints = hints;
        if (master.isBlank()) {
            key = null;
        } else {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(Base64.getDecoder().decode(master), "HmacSHA256"));
            key = new SecretKeySpec(mac.doFinal("tokenhub.stream-pages.v1".getBytes(StandardCharsets.UTF_8)), "AES");
        }
    }

    public void requireKey() {
        if (key == null) throw BizException.serviceUnavailable("REPLAY_KEY_MISSING", "stream storage unavailable");
    }

    private record Encoded(int first, int last, boolean terminal, byte[] body, int size) {}

    private Encoded encode(String rid, int first, boolean tail, List<String> data, int remaining) {
        int last = first + data.size() - 1;
        byte[] plain = json.writeValueAsBytes(data);
        if (data.isEmpty() || last > MAX_EVENTS || plain.length > remaining)
            throw new IllegalStateException("stream storage limit reached");
        return new Encoded(first, last, tail, crypt(true, rid, first, last, tail, plain), plain.length);
    }

    // The UPDATE acquires the ticket before the insert. Its commit is also the
    // first durable delivery checkpoint. No socket I/O happens under this lock.
    int start(String rid, int prompt, int delivered, List<String> events) {
        Encoded page = encode(rid, 1, false, events, MAX_BYTES);
        transactions.executeWithoutResult(tx -> {
            if (db.update("""
                    update requests force index (uk_requests_request_id)
                       set first_content_at=now(3),last_checkpoint_at=now(3),est_prompt_tokens=?,delivered_tokens=?
                     where request_id=? and state='IN_FLIGHT' and (state_reason is null or state_reason='STOPPING')
                       and first_content_at is null and replay_enabled=1
                    """, prompt, delivered, rid) != 1) throw new Closed();
            insertLocked(rid, page);
        });
        return page.size();
    }

    private void insertLocked(String rid, Encoded page) {
        db.update("""
                insert into stream_pages(request_id,first_seq,last_seq,terminal,payload) values (?,?,?,?,?)
                """, rid, page.first(), page.last(), page.terminal(), page.body());
    }

    /** The receipt and its replay evidence commit together. The debit stays separate
     * so recovery can finish billing even if the wallet transaction fails. */
    void seal(String rid, int first, List<String> data, List<String> tail, int remaining, BooleanSupplier claim) {
        Encoded page = data.isEmpty() ? null : encode(rid, first, false, data, remaining);
        Encoded end = encode(rid, first + data.size(), true, tail, remaining - (page == null ? 0 : page.size()));
        transactions.executeWithoutResult(tx -> {
            if (!claim.getAsBoolean()) throw new Closed();
            if (page == null) {
                insertLocked(rid, end);
            } else {
                db.update("""
                    insert into stream_pages(request_id,first_seq,last_seq,terminal,payload)
                    values (?,?,?,0,?),(?,?,?,1,?)
                    """, rid,page.first(),page.last(),page.body(),rid,end.first(),end.last(),end.body());
            }
        });
    }

    int append(String rid, int first, boolean tail, List<String> events, int remaining) {
        Encoded page = encode(rid, first, tail, events, remaining);
        int changed = db.update("""
                insert into stream_pages(request_id,first_seq,last_seq,terminal,payload)
                select request_id,?,?,?,? from requests force index (uk_requests_request_id)
                 where request_id=? and state='IN_FLIGHT' and (state_reason is null or (state_reason='STOPPING' and ?=0)) and replay_enabled=1
                """, first, page.last(), tail, page.body(), rid, tail);
        if (changed != 1) throw new Closed();
        return page.size();
    }

    void published(String rid) { hints.published(rid); }

    static final class Closed extends RuntimeException {}

    record Status(String rid, String state, String reason) {
        boolean finished() { return "AWAITING_USAGE".equals(reason) || "SUCCEEDED".equals(state) || "FAILED".equals(state); }
        boolean complete() { return "SUCCEEDED".equals(state) && !"CLIENT_STOP".equals(reason); }
    }
    record Page(int first, int last, boolean tail, List<String> events) {}

    Status find(Principal me, boolean sdk, String id, boolean byRef) {
        String filter = byRef ? "stop_ref=?" : "request_id=?";
        List<Status> rows = db.query("""
                select request_id,state,state_reason,finished_at <= now(3) - interval 24 hour as expired
                from requests where replay_enabled=1 and user_id=? and
                """ + filter + (sdk ? " and api_key_id=?" : ""),
                (rs,i) -> {
                    if (rs.getBoolean(4)) throw new BizException(HttpStatus.GONE, "ANSWER_EXPIRED", "回答保存期已过");
                    return new Status(rs.getString(1),rs.getString(2),rs.getString(3));
                }, sdk ? new Object[]{me.userId(),id,me.keyId()} : new Object[]{me.userId(),id});
        if (rows.isEmpty()) throw BizException.notFound("STREAM_NOT_FOUND","没有可恢复的回答");
        return rows.getFirst();
    }

    record Read(Status status, List<Page> pages) {}

    /** Called only after a fresh find() has authorized this connection, including
     * the SDK key and 24-hour retention check. A hint changes the cache key, even
     * if the prior lookup is still running. Only immutable successes ignore hints. */
    Read follow(Principal me, boolean sdk, Status authorized, int after, long observed)
            throws InterruptedException {
        String rid = authorized.rid();
        var cacheKey = new ReplayReadCache.Key(rid, after, authorized.complete() ? 0 : observed);
        var batch = hot.get(cacheKey, () -> {
            // State first, then pages. Never publish a prepared DONE frame before settlement.
            Status current = authorized.finished() ? authorized : find(me, sdk, rid, false);
            return new ReplayReadCache.Snapshot(current, encrypted(current, after));
        });
        return new Read(batch.status(), decode(rid, batch.blocks()));
    }

    private List<ReplayReadCache.Block> encrypted(Status status, int after) {
        // Seek to the one page that may straddle the cursor using the existing
        // (request_id,first_seq) primary key. Avoid rescanning long prefixes.
        String sql = """
                select first_seq,last_seq,terminal,payload from stream_pages
                where request_id=? and first_seq>=coalesce(
                    (select max(s.first_seq) from stream_pages s where s.request_id=? and s.first_seq<=?),1)
                  and last_seq>?
                """ + (status.complete() ? "" : " and terminal=0") + " order by first_seq limit 64";
        return db.query(sql, (rs, i) -> new ReplayReadCache.Block(
                rs.getInt(1), rs.getInt(2), rs.getBoolean(3), rs.getBytes(4)),
                status.rid(), status.rid(), after + 1, after);
    }

    private List<Page> decode(String rid, List<ReplayReadCache.Block> blocks) {
        return blocks.stream().map(block -> {
            int first = block.first(), last = block.last();
            boolean tail = block.terminal();
            byte[] bytes = crypt(false, rid, first, last, tail, block.ciphertext());
            List<String> data = List.of(json.readValue(bytes, String[].class));
            if (data.size() != last - first + 1) throw new IllegalStateException("invalid stored page");
            return new Page(first, last, tail, data);
        }).toList();
    }

    /** Recovery only. Check continuity and the authenticated tail under the ticket lock.
     * A temporary DB or key error must abort the transaction so recovery can retry. */
    public boolean hasCompleteReply(String rid) {
        Status sealed = new Status(rid, "SUCCEEDED", null);
        int after = 0;
        while (after < MAX_EVENTS) {
            // Billing must always verify durable evidence, even on a hot read.
            List<Page> batch = decode(rid, encrypted(sealed, after));
            if (batch.isEmpty()) return false;
            for (Page page : batch) {
                if (page.first() != after + 1 || page.last() < page.first()) return false;
                after = page.last();
                if (page.tail()) {
                    return "[DONE]".equals(page.events().getLast()) && after == lastVisible(sealed);
                }
            }
        }
        return false;
    }

    int lastVisible(Status status) {
        Integer last = db.queryForObject("select coalesce(max(last_seq),0) from stream_pages where request_id=?"
                + (status.complete() ? "" : " and terminal=0"), Integer.class,status.rid());
        return last + (status.finished() && !status.complete() ? 1 : 0);
    }

    // A bounded job leaves the accounting rows in place. Access expires even when cleanup is late.
    @Scheduled(fixedDelay = 60000, initialDelay = 30000)
    public void expire() {
        hot.prune();
        db.update("""
            delete from stream_pages where request_id in
              (select request_id from requests where replay_enabled=1 and finished_at<=now(3)-interval 24 hour)
            limit 5000
            """);
    }

    private byte[] crypt(boolean encrypt,String rid,int first,int last,boolean tail,byte[] bytes) {
        requireKey();
        try {
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            byte[] nonce=new byte[12];
            if (encrypt) random.nextBytes(nonce);
            else System.arraycopy(bytes,0,nonce,0,nonce.length);
            cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,key,new GCMParameterSpec(128,nonce));
            cipher.updateAAD((rid+"/"+first+"/"+last+"/"+tail).getBytes(StandardCharsets.US_ASCII));
            if (!encrypt) return cipher.doFinal(bytes,nonce.length,bytes.length-nonce.length);
            byte[] out=new byte[nonce.length+cipher.getOutputSize(bytes.length)];
            System.arraycopy(nonce,0,out,0,nonce.length);
            cipher.doFinal(bytes,0,bytes.length,out,nonce.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("answer storage unavailable",e);
        }
    }
}
