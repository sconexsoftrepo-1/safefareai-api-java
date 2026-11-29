package com.safefare.fleet.dispatch;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(DispatchGpsProperties.class)
public class DispatchConfig {
}
