package com.safefare.fleet.sensor;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({PassengerCountProperties.class, SensorAlertProperties.class})
public class SensorConfig {
}
