package com.safefare.fleet.alarm;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(AlarmAlertProperties.class)
public class AlarmConfig {
}
