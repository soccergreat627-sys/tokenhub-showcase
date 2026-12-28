package com.tokenhub.payment;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class PaymentDisabledTest {
    @Test void sandboxEndpointsAreNotRegisteredByDefault(@Autowired ApplicationContext context) {
        assertThat(context.getBeansOfType(SandboxPaymentController.class)).isEmpty();
    }
}
