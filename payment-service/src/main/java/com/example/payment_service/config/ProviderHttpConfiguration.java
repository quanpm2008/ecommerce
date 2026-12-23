package com.example.payment_service.config;

import java.net.URI;
import java.time.Duration;
import java.time.Clock;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.example.payment_service.client.PaymentGateway;
import com.example.payment_service.client.ProviderHttpGateway;
import com.example.payment_service.client.vnpay.VnpayPaymentGateway;
import com.example.payment_service.client.vnpay.VnpayProperties;

import feign.Request;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(VnpayProperties.class)
public class ProviderHttpConfiguration {
    @Bean
    @ConditionalOnMissingBean(Clock.class)
    Clock paymentClock() {
        return Clock.systemUTC();
    }

    @Bean
    @ConditionalOnExpression("'${payment.provider.type:demo-provider}'.equalsIgnoreCase('demo-provider') && !'${payment.provider.base-url:}'.isBlank()")
    PaymentGateway providerHttpGateway(
            @Value("${payment.provider.base-url}") URI baseUrl,
            @Value("${payment.provider.credential-header:}") String credentialHeader,
            @Value("${payment.provider.credential:}") String credential,
            @Value("${payment.provider.timeout:2s}") Duration timeout,
            @Value("${payment.provider.allow-insecure-http:false}") boolean allowInsecureHttp) {
        return new ProviderHttpGateway(baseUrl, credentialHeader, credential, timeout, allowInsecureHttp);
    }

    @Bean
    @ConditionalOnProperty(name = "payment.provider.type", havingValue = "vnpay")
    PaymentGateway vnpayPaymentGateway(VnpayProperties properties, Clock clock) {
        return new VnpayPaymentGateway(properties, clock);
    }

    @Bean
    Request.Options paymentFeignOptions(@Value("${payment.order.timeout:2s}") Duration timeout) {
        return new Request.Options(timeout, timeout, false);
    }
}
