package com.safefare.fleet.vendor;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.safefare.fleet.reference.ReferenceService;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Temporary, read-only: asks the vendor directly (VendorClient only, nothing is stored). Times are IST. */
@SpringBootTest(properties = {"fleet.vendor.time-zone=Asia/Kolkata", "fleet.vendor.read-timeout=90s"})
@ActiveProfiles("it")
class TmpVendorProbe {

    private static final TypeReference<JsonNode> JSON = new TypeReference<>() {
    };

    @Autowired
    VendorClient vendor;
    @Autowired
    ReferenceService reference;

    @Test
    void probe() {
        String terminal = "71080050829";
        var rt = vendor.post(1L, "/monitor/getRealTimeInfo", Map.of("queryType", "1", "queryParams", List.of(terminal)), JSON);
        System.out.println("PROBE realtime status=" + rt.status() + " code=" + rt.vendorCode() + " msg=" + rt.vendorMessage());
        if (rt.data() != null) {
            System.out.println("PROBE realtime raw=" + rt.data().toString().substring(0, Math.min(1500, rt.data().toString().length())));
        }
        String from = "2026-11-17 17:00:00", to = "2026-11-18 13:00:00";
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("beginTime", from);
        q.put("endTime", to);
        q.put("queryType", 1);
        q.put("queryParam", terminal);
        q.put("filterTime", 0);
        q.put("stopStatus", 0);
        q.put("posStatus", 1);
        var tr = vendor.get(1L, "/track/getTrackList", q, JSON);
        JsonNode list = tr.data() == null ? null : tr.data().path("trackList");
        System.out.println("PROBE track status=" + tr.status() + " code=" + tr.vendorCode() + " msg=" + tr.vendorMessage()
                + " points=" + (list == null ? 0 : list.size()));
        if (list != null && list.size() > 0) {
            System.out.println("PROBE track first=" + list.get(0) + "\nPROBE track last=" + list.get(list.size() - 1));
        }
        List<Integer> ai = reference.activeAlarmTypeIds(Set.of((short) 1, (short) 2, (short) 4, (short) 5));
        List<Integer> routine = reference.activeAlarmTypeIds(Set.of((short) 3));
        for (var e : Map.of("/alarm/recentlyAdasList", ai, "/alarm/getAlarmInfo", routine).entrySet()) {
            var body = new VendorDtos.AlarmQuery(e.getValue(), 1, 100, List.of(terminal), 1, from, to);
            var r = vendor.post(1L, e.getKey(), body, JSON);
            String s = r.data() == null ? "null" : r.data().toString();
            System.out.println("PROBE " + e.getKey() + " types=" + e.getValue().size() + " status=" + r.status() + " code="
                    + r.vendorCode() + " msg=" + r.vendorMessage() + " total=" + r.total() + " data=" + s.substring(0, Math.min(1500, s.length())));
        }
    }
}
