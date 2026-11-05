package com.safefare.fleet.vendor;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.ZoneId;

@Configuration
@EnableConfigurationProperties(VendorProperties.class)
public class VendorConfig {

    @Bean
    RestClient vendorRestClient(VendorProperties properties) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(properties.readTimeout());
        return RestClient.builder().requestFactory(factory).build();
    }

    @Bean
    VendorTimes vendorTimes(VendorProperties properties) {
        return new VendorTimes(ZoneId.of(properties.timeZone()));
    }
}
