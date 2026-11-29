package com.safefare.fleet.vendor;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.time.Instant;
import java.time.ZoneId;

@Configuration
@EnableConfigurationProperties(VendorProperties.class)
public class VendorConfig {

    private static final Logger log = LoggerFactory.getLogger(VendorConfig.class);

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
        ZoneId zone = ZoneId.of(properties.timeZone());
        if (zone.getRules().getOffset(Instant.now()).getTotalSeconds() == 0) {
            // The vendor account sends and expects IST wall times. Read as UTC, every vendor time is stored 5h30m
            // late and every query window (alarms, track / trips) asks for a period 5h30m in the past.
            log.warn("Vendor time zone is {} (UTC offset 0). GPSTrackTech uses the account local time "
                    + "(Asia/Kolkata): set FLEET_VENDOR_TIME_ZONE=Asia/Kolkata or new alarms and trips are not stored", zone);
        } else {
            log.info("Vendor time zone: {}", zone);
        }
        return new VendorTimes(zone);
    }
}
