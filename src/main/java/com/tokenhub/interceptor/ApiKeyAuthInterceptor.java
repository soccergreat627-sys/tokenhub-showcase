package com.tokenhub.interceptor;

import com.tokenhub.common.AuthContext;
import com.tokenhub.common.BizException;
import com.tokenhub.common.Principal;
import com.tokenhub.service.ApiKeyAuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/** 控制台只接受 Redis 中有效的账号会话。外部模型调用只接受 API Key。 */
@Component
@RequiredArgsConstructor
public class ApiKeyAuthInterceptor implements HandlerInterceptor {

    private static final String BEARER = "Bearer ";

    private final ApiKeyAuthService authService;
    private final com.tokenhub.service.ConsoleSessions sessions;
    private final com.tokenhub.service.ApiKeyService keys;
    private final org.springframework.beans.factory.ObjectProvider<com.tokenhub.job.RecoveryJob> recovery;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String endpoint = String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        boolean console=endpoint.startsWith("/api/");
        boolean playground=endpoint.equals("/api/me/chat/completions");
        if(console) response.setHeader("Cache-Control","no-store");
        if (endpoint.equals("/api/session") && "POST".equals(request.getMethod())) return true;
        var job=recovery.getIfAvailable();
        if ((playground || endpoint.startsWith("/v1/")) && job!=null && !job.ready())
            throw BizException.serviceUnavailable("STARTING","gateway is starting");
        // 1. 从请求头里取出 key
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER)
                || java.util.Collections.list(request.getHeaders("Authorization")).size()!=1) {
            throw unauthorized();
        }

        // 2. 他是谁？先问 Redis，没有再查库
        String credential=header.substring(BEARER.length()).trim();
        if (credential.isBlank() || credential.contains(",")) throw unauthorized();
        Principal me;
        if (console) me = sessions.verify(credential);
        else if (endpoint.equals("/v1/chat/completions")) me = authService.forQuote(credential);
        else me = authService.authenticate(credential);
        if (me == null) {
            throw unauthorized();
        }

        // 3. 管理接口只给管理员。问的是 Spring 挑中了哪个接口，不看他网址怎么写：/api/%61dmin/ 解码以后也是 /api/admin/

        if (endpoint.startsWith("/api/admin/") && !"ADMIN".equals(me.role())) {
            throw BizException.forbidden("FORBIDDEN", "admin role required");
        }
        if (endpoint.startsWith("/api/me/") && !"MEMBER".equals(me.role())) {
            throw BizException.forbidden("FORBIDDEN", "请使用成员账号访问个人控制台");
        }

        if (playground) {
            if (java.util.Collections.list(request.getHeaders("X-Console-Key-Id")).size() > 1)
                throw BizException.badRequest("INVALID_CALL_KEY", "每次调用只能选择一把密钥");
            long keyId=keys.forPlayground(me.userId(),request.getHeader("X-Console-Key-Id"));
            me=new Principal(me.userId(),me.role(),keyId);
        }
        if (console && !playground && !"GET".equals(request.getMethod())) {
            String accept=request.getHeader("Accept");
            if(accept!=null) {
                try {
                    var types=org.springframework.http.MediaType.parseMediaTypes(accept);
                    if(types.stream().noneMatch(t->t.getQualityValue()>0 && t.isCompatibleWith(org.springframework.http.MediaType.APPLICATION_JSON))) {
                        response.setStatus(406);
                        return false;
                    }
                } catch(IllegalArgumentException ex) {
                    response.setStatus(406);
                    return false;
                }
            }
        }
        // 4. 存起来，这次请求后面都能取到
        AuthContext.set(me);
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        AuthContext.clear();      // 线程会被复用，不清掉，下一个人会变成上一个人
    }

    /** 不管哪一步没过，都说同一句话，不告诉攻击者错在哪。 */
    private static BizException unauthorized() {
        return BizException.unauthorized("UNAUTHORIZED", "missing or invalid credentials");
    }
}
