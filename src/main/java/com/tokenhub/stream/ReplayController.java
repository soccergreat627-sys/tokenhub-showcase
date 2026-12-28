package com.tokenhub.stream;

import com.tokenhub.common.AuthContext;
import com.tokenhub.common.BizException;
import com.tokenhub.common.Principal;
import com.tokenhub.common.V1ErrorHandler.OpenAiError;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.HandlerMapping;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Read-only subscriptions never call a provider, reserve funds or acquire a paid generation slot. */
@RestController
@RequestMapping({"/api/me/streams","/v1/streams"})
@RequiredArgsConstructor
public class ReplayController {
    private final ReplayStore store;
    private final ObjectMapper mapper;
    private final ReplayHints hints;
    private final StreamStops stops;
    private final Semaphore readers = new Semaphore(128);

    // SDK clients also need an explicit cancellation path after a socket close stops
    // meaning "cancel". Verify both user and key before touching a generation.
    @PostMapping({"/{rid}/stop", "/by-ref/{ref}/stop"})
    public java.util.Map<String,Object> stop(@PathVariable(required=false) String rid,
            @PathVariable(required=false) String ref, HttpServletRequest request) {
        validate(rid,ref,0);
        Principal me=AuthContext.current();
        var status=store.find(me,sdk(request),ref==null ? rid : ref,ref!=null);
        return stops.requestStatus(status.rid(),me.userId());
    }

    private static boolean sdk(HttpServletRequest request) {
        return String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)).startsWith("/v1/");
    }

    private static void validate(String rid,String ref,int after) {
        if (after < 0 || after > ReplayStore.MAX_EVENTS+1 ||
               (rid!=null && !rid.matches("[0-9A-Za-z]{26}")) ||
               (ref!=null && !ref.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")))
            throw BizException.badRequest("INVALID_CURSOR","无效的回答编号或续传位置");
    }

    @GetMapping({"/{rid}", "/by-ref/{ref}"})
    public void follow(@PathVariable(required=false) String rid, @PathVariable(required=false) String ref,
                       @RequestParam(defaultValue="0") int after, HttpServletRequest request,
                       HttpServletResponse response) {
        validate(rid,ref,after);
        boolean sdk = sdk(request);
        Principal me = AuthContext.current();
        if (!readers.tryAcquire()) throw BizException.serviceUnavailable("TOO_MANY_READERS","请稍后重连");
        try {
            var status = store.find(me,sdk,ref == null ? rid : ref,ref!=null);
            String id=status.rid();
            if (after > 0 && after > store.lastVisible(status)) {
                status=store.find(me,sdk,id,false);
                if (after > store.lastVisible(status)) throw BizException.conflict("CURSOR_AHEAD","续传位置超出已保存范围");
            }
            headers(response,id);
            if ("HEAD".equals(request.getMethod())) return;
            long until=System.nanoTime()+TimeUnit.MINUTES.toNanos(12);
            long heartbeat=System.nanoTime();
            while (System.nanoTime()<until) {
                long observed = hints.version(id);
                var batch = store.follow(me, sdk, status, after, observed);
                status = batch.status();
                var pages = batch.pages();
                for (var page:pages) {
                    if (page.first()>after+1) throw new IOException("unavailable answer page");
                    for(int n=after+1;n<=page.last();n++) {
                        frame(response,n,page.events().get(n-page.first()));
                        after=n;
                    }
                    if (page.tail()) return;
                }
                if (pages.size() == 64) {
                    // Large responses span several cached batches. Recheck the
                    // retention deadline if the socket was slow during delivery.
                    status = store.find(me, sdk, id, false);
                    continue;
                }
                if (status.finished()) {
                    if (!status.complete() && after < store.lastVisible(status))
                        frame(response,after+1,error(mapper,status.reason(),id));
                    return;
                }
                if (System.nanoTime()-heartbeat>TimeUnit.SECONDS.toNanos(10)) {
                    response.getOutputStream().write(": waiting\n\n".getBytes(StandardCharsets.UTF_8));
                    response.flushBuffer();
                    heartbeat=System.nanoTime();
                }
                hints.await(id,observed,400);
            }
        } catch (IOException disconnected) {
            // Only a reader has gone away. Never signal StreamStops here.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            readers.release();
        }
    }

    static void headers(HttpServletResponse response,String id) {
        response.setStatus(200);
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("Cache-Control","no-store, no-transform");
        response.setHeader("X-Accel-Buffering","no");
        response.setHeader("X-Request-Id",id);
        response.setHeader("X-Answer-Retention-Hours","24");
    }

    static void frame(HttpServletResponse response,int seq,String data) throws IOException {
        var out=response.getOutputStream();
        out.write(("id: "+seq+"\ndata: "+data+"\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    static String error(ObjectMapper mapper,String reason,String rid) {
        String type=switch(reason == null ? "" : reason) {
            case "CLIENT_STOP","AWAITING_USAGE" -> "client_stop";
            case "UPSTREAM_STALLED","UPSTREAM_TIMEOUT" -> "upstream_timeout";
            case "UPSTREAM_BROKEN","UPSTREAM_BAD_RESPONSE" -> "upstream_error";
            default -> "server_error";
        };
        String code=type.equals("server_error") ? "internal_error" : type;
        return mapper.writeValueAsString(new OpenAiError(new OpenAiError.ErrorBody(
            "the answer was cut off before it was finished",type,code,rid)));
    }
}
