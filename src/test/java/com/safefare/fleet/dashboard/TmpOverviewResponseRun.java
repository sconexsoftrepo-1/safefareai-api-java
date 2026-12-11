package com.safefare.fleet.dashboard;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.monitor.MonitorService;
import com.safefare.fleet.security.AuthPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Set;

/**
 * Temporary: writes the real GET /api/v1/dashboard/overview response for tenant 1 (user 73, FLEET OWNER) to
 * docs/overview-api-real-response.txt, with GET /api/v1/monitor/realtime for comparison. Pollers are off (profile it);
 * the vendor time zone matches the server (Asia/Kolkata) because the live refresh stores device states.
 */
@SpringBootTest(properties = {"fleet.vendor.time-zone=Asia/Kolkata", "fleet.vendor.read-timeout=90s"})
@ActiveProfiles("it")
class TmpOverviewResponseRun {

    @Autowired
    DashboardService dashboard;
    @Autowired
    MonitorService monitor;
    @Autowired
    ObjectMapper mapper;

    @Test
    void writeOverview() throws Exception {
        AuthPrincipal me = new AuthPrincipal(73L, 1L, null, 2L, "FLEET OWNER", Set.of("device.read", "alarm.read"));
        ObjectMapper pretty = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
        String overview = pretty.writeValueAsString(ApiResponse.ok(dashboard.overview(me)));
        String realtime = pretty.writeValueAsString(ApiResponse.sourced(monitor.realtime(1L, null)));
        String text = "REAL RESPONSE: GET /api/v1/dashboard/overview\n"
                + "Generated: " + Instant.now() + " (UTC)\n"
                + "Tenant 1, user 73 (Ganesh Travels, FLEET OWNER), real database and real GPSTrackTech vendor.\n"
                + "Times in the JSON are IST (+05:30), the API time zone.\n\n"
                + overview + "\n\n\n"
                + "FOR COMPARISON: GET /api/v1/monitor/realtime (same moment)\n\n"
                + realtime + "\n";
        Path out = Path.of("docs", "overview-api-real-response.txt");
        Files.writeString(out, text, StandardCharsets.UTF_8);
        System.out.println("WROTE " + out.toAbsolutePath());
    }
}
