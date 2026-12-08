package com.example.gateway_service.web;

import java.net.URI;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** AWS-only trust boundary from docs/plans/active/aws-ec2-terraform.md, step 6. Disabled for direct/local traffic. */
@ConfigurationProperties("gateway.alb")
record AlbProxyProperties(boolean enabled, List<String> trustedCidrs, URI publicOrigin, boolean cloudfrontEnabled,
		boolean apiGatewayEnabled) {
}
