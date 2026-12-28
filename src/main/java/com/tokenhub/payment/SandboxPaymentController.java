package com.tokenhub.payment;

import com.tokenhub.common.AuthContext;
import com.tokenhub.common.BizException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** No public merchant callback exists. Only an authenticated sandbox operator can act as the provider. */
@RestController
@Profile("payment-sandbox & !prod & !production")
@ConditionalOnProperty(name="tokenhub.payment.sandbox", havingValue="true")
class SandboxPaymentController {
    private final PaymentService payments;

    SandboxPaymentController(PaymentService payments, JdbcTemplate db, @Value("${server.address:}") String address) {
        String schema=db.queryForObject("select database()",String.class);
        if (!"127.0.0.1".equals(address) || !List.of("tokenhub_test","tokenhub_paytest").contains(schema))
            throw new IllegalStateException("The payment sandbox requires loopback and a dedicated test schema");
        this.payments=payments;
    }

    record Purchase(String product,String idempotencyKey) {}

    @PostMapping("/api/me/sandbox/payments")
    public PaymentService.Order create(HttpServletRequest request, @RequestBody Purchase order) {
        return payments.create(actor(request,false),order.product(),order.idempotencyKey());
    }

    @GetMapping("/api/me/sandbox/payments/{id}")
    public PaymentService.Order get(HttpServletRequest request,@PathVariable String id) {
        return payments.get(actor(request,false),id);
    }

    @PostMapping("/api/admin/sandbox/payment-events")
    public PaymentService.Receipt confirm(HttpServletRequest request,@RequestBody PaymentService.Notice event) {
        return payments.acceptVerified(event,actor(request,true));
    }

    @GetMapping("/api/admin/sandbox/payments/{id}/events")
    public List<Map<String,Object>> events(HttpServletRequest request,@PathVariable String id) {
        actor(request,true);
        return payments.history(id);
    }

    private long actor(HttpServletRequest request,boolean admin) {
        var p=AuthContext.current();
        if (!"127.0.0.1".equals(request.getRemoteAddr()) || request.getHeader("Forwarded")!=null ||
                request.getHeader("X-Forwarded-For")!=null || p==null || p.keyId()!=null ||
                (admin && !"ADMIN".equals(p.role()))) {
            throw BizException.forbidden("SANDBOX_RESTRICTED","仅允许本机授权会话访问支付沙箱");
        }
        return p.userId();
    }
}
