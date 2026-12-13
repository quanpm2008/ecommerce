package com.example.assistant_service.client;

import feign.Logger;
import feign.Retryer;
import org.springframework.context.annotation.Bean;

/** Keep Authorization headers and internal credentials out of Feign logs. */
public class IdentityFeignConfiguration {
	@Bean
	Logger.Level identityLogLevel() {
		return Logger.Level.NONE;
	}

	@Bean
	Retryer identityRetryer() {
		return Retryer.NEVER_RETRY;
	}
}
