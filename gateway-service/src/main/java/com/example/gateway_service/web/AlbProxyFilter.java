package com.example.gateway_service.web;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;

import com.example.gateway_service.error.ErrorCode;
import com.example.gateway_service.error.ErrorWriter;
import io.netty.util.NetUtil;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.util.UriComponentsBuilder;

import reactor.core.publisher.Mono;

/**
 * ALB appends its socket client's IP to XFF. Direct ALB mode trusts that final literal; CloudFront VPC-origin
 * mode trusts the preceding viewer literal appended by CloudFront. Both require an ALB subnet peer and sole ALB SG ingress.
 * HTTP API mode instead uses API Gateway's overwritten source-IP header, never a viewer-supplied XFF hop.
 * Normalize before CORS, rate limits and security; share the validated IP with access logging at response commit.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
class AlbProxyFilter implements WebFilter {

	private static final String XFF = "X-Forwarded-For";
	private static final String API_CLIENT_IP = "X-Ecommerce-Client-Ip";
	static final String CLIENT_ADDRESS_ATTRIBUTE = AlbProxyFilter.class.getName() + ".clientAddress";

	private final boolean enabled;
	private final boolean cloudfrontEnabled;
	private final boolean apiGatewayEnabled;
	private final List<Subnet> trusted;
	private final URI origin;
	private final ErrorWriter errors;

	AlbProxyFilter(AlbProxyProperties properties, ErrorWriter errors,
			@Value("${server.forward-headers-strategy:}") String forwardHeadersStrategy) {
		this.enabled = properties.enabled();
		this.cloudfrontEnabled = properties.cloudfrontEnabled();
		this.apiGatewayEnabled = properties.apiGatewayEnabled();
		if (apiGatewayEnabled && (!enabled || cloudfrontEnabled)) {
			throw new IllegalArgumentException("gateway.alb.api-gateway-enabled requires ALB trust and excludes CloudFront mode");
		}
		if (cloudfrontEnabled && !enabled) {
			throw new IllegalArgumentException("gateway.alb.cloudfront-enabled requires gateway.alb.enabled");
		}
		this.errors = errors;
		if (!enabled) {
			this.trusted = List.of();
			this.origin = null;
			return;
		}
		if (!"none".equalsIgnoreCase(forwardHeadersStrategy)) {
			throw new IllegalArgumentException("ALB mode requires server.forward-headers-strategy=none");
		}
		URI publicOrigin = properties.publicOrigin();
		if (publicOrigin == null || !"https".equalsIgnoreCase(publicOrigin.getScheme())
				|| publicOrigin.getHost() == null || publicOrigin.getUserInfo() != null
				|| publicOrigin.getRawQuery() != null || publicOrigin.getRawFragment() != null
				|| (publicOrigin.getPort() != -1 && publicOrigin.getPort() != 443)
				|| (!publicOrigin.getRawPath().isEmpty() && !"/".equals(publicOrigin.getRawPath()))) {
			throw new IllegalArgumentException("gateway.alb.public-origin must be an HTTPS origin on port 443");
		}
		if (properties.trustedCidrs() == null || properties.trustedCidrs().isEmpty()) {
			throw new IllegalArgumentException("gateway.alb.trusted-cidrs must contain the ALB subnet CIDRs");
		}
		this.origin = publicOrigin;
		this.trusted = properties.trustedCidrs().stream().map(Subnet::parse).toList();
	}

	@Override
	public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
		if (!enabled) {
			return chain.filter(exchange);
		}
		ServerHttpRequest request = exchange.getRequest();
		InetSocketAddress remote = request.getRemoteAddress();
		InetAddress peer = remote == null ? null : remote.getAddress();
		boolean trustedPeer = peer != null && trusts(peer);
		boolean health = (request.getMethod() == HttpMethod.GET || request.getMethod() == HttpMethod.HEAD)
				&& ("/actuator/health".equals(request.getURI().getRawPath())
						|| "/actuator/health/readiness".equals(request.getURI().getRawPath()));
		// Host-network Compose probes the bound private IP, not loopback. Only exact health endpoints may use that local peer.
		if (health && peer != null) {
			InetSocketAddress local = request.getLocalAddress();
			if (trustedPeer || peer.isLoopbackAddress() || (local != null && peer.equals(local.getAddress()))) {
				return chain.filter(exchange.mutate()
						.request(request.mutate().headers(AlbProxyFilter::stripForwarded).build()).build());
			}
		}
		if (!trustedPeer) {
			return errors.write(exchange, ErrorCode.FORBIDDEN);
		}
		List<String> values = request.getHeaders().get(apiGatewayEnabled ? API_CLIENT_IP : XFF);
		byte[] address = apiGatewayEnabled
				? (values != null && values.size() == 1 ? literal(values.getFirst().trim()) : null)
				: forwardedClient(values, cloudfrontEnabled ? 2 : 1);
		if (address == null) {
			return errors.write(exchange, ErrorCode.VALIDATION_ERROR, "The forwarding metadata is not valid.");
		}
		InetAddress client = ipAddress(address);
		exchange.getAttributes().put(CLIENT_ADDRESS_ATTRIBUTE, client);
		URI normalized = UriComponentsBuilder.fromUri(request.getURI()).scheme("https")
				.userInfo(null).host(origin.getHost()).port(443).fragment(null).build(true).toUri();
		ServerHttpRequest withClient = request.mutate().uri(normalized)
				.remoteAddress(new InetSocketAddress(client, 0))
				.headers(headers -> {
					stripForwarded(headers);
					headers.set(HttpHeaders.HOST, origin.getHost());
				}).build();
		return chain.filter(exchange.mutate().request(withClient).build());
	}

	private static byte[] forwardedClient(List<String> headers, int hops) {
		if (headers == null) {
			return null;
		}
		for (int i = headers.size() - 1; i >= 0; i--) {
			String value = headers.get(i);
			int end = value.length();
			do {
				int comma = value.lastIndexOf(',', end - 1);
				byte[] address = literal(value.substring(comma + 1, end).trim());
				if (address == null) {
					return null;
				}
				if (--hops == 0) {
					return address;
				}
				end = comma;
			} while (end >= 0);
		}
		return null;
	}

	private boolean trusts(InetAddress peer) {
		byte[] address = peer.getAddress();
		for (Subnet subnet : trusted) {
			if (subnet.matches(address)) {
				return true;
			}
		}
		return false;
	}

	private static void stripForwarded(HttpHeaders headers) {
		headers.remove(API_CLIENT_IP);
		headers.headerNames().removeIf(name -> name.equalsIgnoreCase("Forwarded")
				|| name.regionMatches(true, 0, "X-Forwarded-", 0, 12));
	}

	private static byte[] literal(String value) {
		// ALB client-port preservation is disabled. Brackets, zone IDs and hostnames are not client literals here.
		if (value.isEmpty() || value.charAt(0) == '[' || value.indexOf('%') >= 0) {
			return null;
		}
		return NetUtil.createByteArrayFromIpAddressString(value);
	}

	private static InetAddress ipAddress(byte[] address) {
		try {
			return InetAddress.getByAddress(address);
		}
		catch (UnknownHostException impossibleLength) {
			throw new IllegalStateException("Invalid literal address length", impossibleLength);
		}
	}

	private record Subnet(byte[] network, int prefix) {
		static Subnet parse(String cidr) {
			int slash = cidr.lastIndexOf('/');
			byte[] network = slash < 0 ? null : literal(cidr.substring(0, slash));
			if (network == null) {
				throw new IllegalArgumentException("gateway.alb.trusted-cidrs requires literal IP subnet CIDRs");
			}
			int prefix;
			try {
				prefix = Integer.parseInt(cidr.substring(slash + 1));
			}
			catch (NumberFormatException ex) {
				throw new IllegalArgumentException("gateway.alb.trusted-cidrs contains an invalid prefix length");
			}
			if (prefix < 0 || prefix > network.length * 8) {
				throw new IllegalArgumentException("gateway.alb.trusted-cidrs prefix is outside the address family");
			}
			return new Subnet(network, prefix);
		}

		boolean matches(byte[] address) {
			if (address.length != network.length) {
				return false;
			}
			int bytes = prefix / 8;
			for (int i = 0; i < bytes; i++) {
				if (address[i] != network[i]) {
					return false;
				}
			}
			int bits = prefix % 8;
			int mask = 0xff << (8 - bits);
			return bits == 0 || (address[bytes] & mask) == (network[bytes] & mask);
		}
	}
}
