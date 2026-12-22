package com.example.assistant_service.config;

import java.time.Clock;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.client.RestClient;

@Configuration
@EnableScheduling
@EnableConfigurationProperties({AssistantProperties.class, AssistantMaintenanceProperties.class})
public class AssistantConfig {

	@Bean
	Clock assistantClock() {
		return Clock.systemUTC();
	}

	@Bean
	@Primary
	RestClient.Builder directRestClientBuilder() {
		return RestClient.builder();
	}

	@Bean
	@LoadBalanced
	RestClient.Builder loadBalancedRestClientBuilder() {
		return RestClient.builder();
	}

	@Bean(destroyMethod = "close")
	ExecutorService assistantVirtualExecutor() {
		return Executors.newVirtualThreadPerTaskExecutor();
	}
}
