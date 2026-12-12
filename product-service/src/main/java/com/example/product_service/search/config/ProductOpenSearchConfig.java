package com.example.product_service.search.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.util.Timeout;
import org.opensearch.client.json.jackson.JacksonJsonpMapper;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Configures the Apache HttpClient 5 backed {@link OpenSearchClient} when OpenSearch is enabled.
 */
@Configuration
@EnableConfigurationProperties(ProductOpenSearchProperties.class)
public class ProductOpenSearchConfig {

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "product.search.engine", havingValue = "opensearch")
    public OpenSearchTransport openSearchTransport(ProductOpenSearchProperties properties) {
        ProductOpenSearchProperties.OpenSearch os = properties.getOpensearch();
        List<HttpHost> hosts = os.getUris().stream()
                .map(URI::create)
                .map(uri -> new HttpHost(
                        uri.getScheme() != null ? uri.getScheme() : "http",
                        uri.getHost(),
                        uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80)))
                .toList();

        ObjectMapper objectMapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        ApacheHttpClient5TransportBuilder builder = ApacheHttpClient5TransportBuilder
                .builder(hosts.toArray(HttpHost[]::new))
                .setMapper(new JacksonJsonpMapper(objectMapper))
                .setRequestConfigCallback(requestConfig -> applyTimeouts(requestConfig, os))
                .setHttpClientConfigCallback(httpClient -> {
                    httpClient.disableContentCompression();
                    var connManager = PoolingAsyncClientConnectionManagerBuilder.create()
                            .setMaxConnTotal(100)
                            .setMaxConnPerRoute(50)
                            .build();
                    httpClient.setConnectionManager(connManager);
                    if (os.getUsername() != null && !os.getUsername().isBlank()) {
                        BasicCredentialsProvider credentials = new BasicCredentialsProvider();
                        credentials.setCredentials(
                                new AuthScope(null, -1),
                                new UsernamePasswordCredentials(os.getUsername(), os.getPassword().toCharArray()));
                        httpClient.setDefaultCredentialsProvider(credentials);
                    }
                    return httpClient;
                });

        return builder.build();
    }

    @Bean
    @ConditionalOnProperty(name = "product.search.engine", havingValue = "opensearch")
    public OpenSearchClient openSearchClient(OpenSearchTransport transport) {
        return new OpenSearchClient(transport);
    }

    private static RequestConfig.Builder applyTimeouts(
            RequestConfig.Builder builder, ProductOpenSearchProperties.OpenSearch os) {
        return builder
                .setConnectTimeout(Timeout.of(os.getConnectTimeoutMs(), TimeUnit.MILLISECONDS))
                .setConnectionRequestTimeout(Timeout.of(os.getConnectTimeoutMs(), TimeUnit.MILLISECONDS))
                .setResponseTimeout(Timeout.of(os.getSocketTimeoutMs(), TimeUnit.MILLISECONDS));
    }
}
