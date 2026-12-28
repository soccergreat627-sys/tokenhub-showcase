package com.tokenhub.payment;

import com.tokenhub.billing.ReservationService;
import com.tokenhub.billing.ReserveCommand;
import com.tokenhub.billing.SettlementService;
import com.tokenhub.common.BizException;
import com.tokenhub.common.Ulid;
import com.tokenhub.entity.User;
import com.tokenhub.service.*;
import com.tokenhub.support.Races;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"tokenhub.payment.sandbox=true","server.address=127.0.0.1"})
@ActiveProfiles("payment-sandbox")
@AutoConfigureMockMvc
@Transactional
class PaymentIntegrationTest {
    @Autowired PaymentService payments;
    @Autowired UserService users;
    @Autowired WalletService wallets;
    @Autowired ApiKeyService keys;
    @Autowired ConsoleSessions sessions;
    @Autowired ReservationService reservations;
    @Autowired SettlementService settlement;
    @Autowired ReconciliationService reconciliation;
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;

    private User member;
    private long owner;
    private User admin;
    private String id;
    private String ref;

    @BeforeEach
    void setup() {
        member=users.create("buyer_"+Ulid.next(), "MEMBER");
        owner=member.getId();
        admin=users.create("operator_"+Ulid.next(), "ADMIN");
        id=payments.create(owner,"CREDIT_10","cart").orderId();
        ref=Ulid.next();
    }

    private String login(User u) {
        String password=Ulid.next();
        sessions.setPassword(u.getId(),password);
        return "Bearer "+sessions.login(u.getUsername(),password).token();
    }

    private PaymentService.Notice event(String kind) {
        return new PaymentService.Notice(Ulid.next(),id,ref,kind,"1000","CNY");
    }

    private PaymentService.Receipt accept(PaymentService.Notice e) {
        return payments.acceptVerified(e,admin.getId());
    }

    private void balance(String expected,int count) {
        assertThat(wallets.get(owner).getBalance()).isEqualByComparingTo(expected);
        assertThat(wallets.ledger(owner,null,100)).hasSize(count);
        assertThat(reconciliation.run(owner).ok()).isTrue();
    }

    @Test void consoleScopeAndAdminOnlyNotification() throws Exception {
        String buyer=login(member);
        String operator=login(admin);
        String path="/api/me/sandbox/payments";
        String callback="/api/admin/sandbox/payment-events";
        String body="""
            {"eventId":"%s","orderId":"%s","paymentRef":"%s","kind":"PAID","amountMinor":"1000","currency":"CNY"}
            """.formatted(Ulid.next(),id,ref);
        mvc.perform(post(path).header("Authorization",buyer).contentType("application/json")
                .content("{\"product\":\"CREDIT_10\",\"idempotencyKey\":\"cart\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.orderId").value(id));
        mvc.perform(get(path+"/"+id).header("Authorization",operator)).andExpect(status().isForbidden());
        String other=login(users.create("other_"+Ulid.next(),"MEMBER"));
        mvc.perform(get(path+"/"+id).header("Authorization",other)).andExpect(status().isNotFound());
        mvc.perform(post(callback).contentType("application/json").content(body)).andExpect(status().isUnauthorized());
        mvc.perform(post(callback).header("Authorization",buyer).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        mvc.perform(post(callback).header("Authorization",operator).header("Forwarded","for=127.0.0.1")
                .contentType("application/json").content(body)).andExpect(status().isForbidden());
        balance("0",0);
        mvc.perform(post(callback).header("Authorization",operator).contentType("application/json").content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PAID"));
        mvc.perform(get("/api/admin/sandbox/payments/"+id+"/events").header("Authorization",operator))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].actorId").value(admin.getId().intValue()));
        balance("10",1);
    }

    @Test void orderKeysAreOwnerScopedAndOnlyAllowTheServerCatalogue() {
        assertThat(payments.create(owner,"CREDIT_10","cart").orderId()).isEqualTo(id);
        assertThat(payments.create(admin.getId(),"CREDIT_50","cart").orderId()).isNotEqualTo(id);
        assertThatThrownBy(()->payments.create(owner,"CREDIT_50","cart")).isInstanceOf(BizException.class);
        assertThatThrownBy(()->payments.create(owner,"CREDIT_999999","new")).isInstanceOf(BizException.class);
        balance("0",0);
    }

    @Test void amountCurrencyAndEventIdentityAreBoundToOneOrder() {
        var paid=event("PAID");
        for (String cents : new String[]{"1001","999","10.00","-1000","1e3",null})
            assertThatThrownBy(()->accept(new PaymentService.Notice(paid.eventId(),id,ref,"PAID",cents,"CNY")))
                    .isInstanceOf(BizException.class);
        assertThatThrownBy(()->accept(new PaymentService.Notice(paid.eventId(),id,ref,"PAID","1000","USD")))
                .isInstanceOf(BizException.class);
        assertThat(payments.history(id)).isEmpty();
        accept(paid);
        assertThatThrownBy(()->accept(new PaymentService.Notice(paid.eventId(),id,ref,"REFUNDED","1000","CNY")))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(()->accept(new PaymentService.Notice(Ulid.next(),id,Ulid.next(),"REFUNDED","1000","CNY")))
                .isInstanceOf(BizException.class);
        balance("10",1);
    }

    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void duplicateExternalTransactionOrEventCannotCreditAnotherOrder() {
        var paid=event("PAID");
        accept(paid);
        id=payments.create(owner,"CREDIT_10","other").orderId();
        assertThatThrownBy(()->accept(event("PAID"))).isInstanceOf(BizException.class);
        assertThatThrownBy(()->accept(new PaymentService.Notice(paid.eventId(),id,Ulid.next(),"PAID","1000","CNY")))
                .isInstanceOf(BizException.class);
        assertThat(payments.get(owner,id).state()).isEqualTo("OPEN");
        assertThat(payments.history(id)).isEmpty();
        balance("10",1);
    }

    @Test void refundArrivesFirstAndLatePaymentHasZeroNetEffect() {
        var refund=event("REFUNDED");
        assertThat(accept(refund).state()).isEqualTo("REFUND_FIRST");
        balance("0",0);
        assertThat(accept(event("PAID")).state()).isEqualTo("REFUNDED");
        assertThat(accept(refund).replayed()).isTrue();
        assertThat(accept(event("PAID")).changed()).isFalse();
        balance("0",2);
    }

    @Test void heldCreditRequiresAnExplicitFollowUpAfterRelease() {
        accept(event("PAID"));
        long key=keys.create(owner,"k").entity().getId();
        String rid=reservations.reserve(new ReserveCommand(owner,key,"hold",BigDecimal.ONE)).getRequestId();
        var refund=event("REFUNDED");
        assertThat(accept(refund).state()).isEqualTo("REFUND_PENDING");
        assertThat(wallets.get(owner).getReserved()).isEqualByComparingTo("1");
        assertThat(reconciliation.run(owner).checks()).anyMatch(c->c.code().equals("REFUND_PENDING")&&!c.ok());
        balance("10",1);
        settlement.release(rid,"TEST");
        assertThat(accept(refund).replayed()).isTrue();
        assertThat(accept(event("REFUNDED")).changed()).isFalse();
        assertThat(accept(event("RETRY_REFUND")).state()).isEqualTo("REFUNDED");
        balance("0",2);
    }

    @Test @Transactional(propagation=Propagation.NOT_SUPPORTED)
    void sameAndDifferentEventIdsRaceOnAnOrderWithoutDoubleCreditOrDebit() throws Exception {
        var payment=event("PAID");
        assertThat(Races.run(12,i->accept(payment).changed())).isEqualTo(1);
        assertThat(payments.history(id)).hasSize(1);
        balance("10",1);
        assertThat(Races.run(12,i->accept(event("REFUNDED")).changed())).isEqualTo(1);
        assertThat(payments.history(id)).hasSize(13);
        balance("0",2);
    }

    @Test void reconciliationCatchesWrongTypeAndOrphanEvenWithCorrectBalance() {
        accept(event("PAID"));
        db.update("update wallet_ledger set entry_type='GRANT' where idem_key=?","payment:"+id);
        assertThat(reconciliation.run(owner).checks()).anyMatch(c->c.code().equals("PAYMENT_LEDGER")&&!c.ok());
        db.update("update wallet_ledger set entry_type='PAYMENT',idem_key=? where idem_key=?",
                "payment:"+Ulid.next(),"payment:"+id);
        assertThat(reconciliation.run(owner).checks()).filteredOn(c->c.code().equals("PAYMENT_LEDGER"))
                .singleElement().satisfies(c->assertThat(c.rows()).hasSize(2));
    }
}
