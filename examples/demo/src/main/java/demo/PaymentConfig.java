package demo;

import org.springframework.beans.factory.annotation.Value;

public class PaymentConfig {
    @Value("${payment.timeout:3000}")
    int timeout;

    @Value("${payment.retrycount:1}")
    int retryCount;

    @Value("${feature.new-checkout}")
    boolean newCheckout;

    @Value("${app.${region}.timeout}")
    int nested;
}
