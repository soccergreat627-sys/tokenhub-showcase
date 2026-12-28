package com.tokenhub.billing;

import com.tokenhub.common.BizException;
import org.springframework.http.HttpStatus;

/** 可用额度不够。是 BizException 的子类：网眼照样接住变成 402；单独一个类是为了测试和调用方能精确 catch 它。 */
public class InsufficientCreditException extends BizException {

    public InsufficientCreditException() {
        super(HttpStatus.PAYMENT_REQUIRED, "INSUFFICIENT_CREDIT", "insufficient credit");
    }
}