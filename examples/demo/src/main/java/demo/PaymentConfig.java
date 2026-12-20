package demo;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@ConditionalOnProperty(prefix = "feature", name = "new-checkout")
public class PaymentConfig {
    @Value("${payment.timeout:3000}")
    int timeout;

    @Value("${payment.retrycount:1}")
    int retryCount;

    @Value("${payment.webhook-url}")
    String webhookUrl;

    @Value("${app.${region:cn}.endpoint}")
    String regionalEndpoint;
}
