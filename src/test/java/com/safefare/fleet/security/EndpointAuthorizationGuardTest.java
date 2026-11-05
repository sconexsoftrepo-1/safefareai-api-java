package com.safefare.fleet.security;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Build-time guard: every API method declares the permission it needs, and no check uses a retired CRUD-style
 * legacy code. Only self-service and public endpoints are exempt.
 */
class EndpointAuthorizationGuardTest {

    /** Caller-scoped or public by design (login/refresh/logout, own profile, own notifications and push tokens). */
    private static final Set<String> EXEMPT_CONTROLLERS = Set.of("AuthController", "MeController",
            "NotificationController", "PushTokenController");
    /** Shared reference data: reads are open to every signed-in user; writes need reference.manage. */
    private static final String REFERENCE_CONTROLLER = "ReferenceController";
    private static final Set<String> LEGACY = Set.of("user.manage", "device.manage", "driver.manage", "geofence.manage",
            "group.write", "alarm.rule.manage", "trip.manage");
    private static final Pattern CODE = Pattern.compile("'([a-z][a-z0-9_.]+)'");

    @Test
    void everyEndpointRequiresAnExplicitPermissionAndNoLegacyCodeIsChecked() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<String> unguarded = new ArrayList<>();
        List<String> legacy = new ArrayList<>();
        int endpoints = 0;
        for (var candidate : scanner.findCandidateComponents("com.safefare.fleet")) {
            Class<?> type = Class.forName(candidate.getBeanClassName());
            PreAuthorize classRule = AnnotatedElementUtils.findMergedAnnotation(type, PreAuthorize.class);
            for (Method m : type.getDeclaredMethods()) {
                if (!Modifier.isPublic(m.getModifiers()) || !AnnotatedElementUtils.hasAnnotation(m, RequestMapping.class)) {
                    continue;
                }
                endpoints++;
                PreAuthorize rule = AnnotatedElementUtils.findMergedAnnotation(m, PreAuthorize.class);
                if (rule == null) {
                    rule = classRule;
                }
                String name = type.getSimpleName() + "." + m.getName();
                boolean exempt = EXEMPT_CONTROLLERS.contains(type.getSimpleName())
                        || (REFERENCE_CONTROLLER.equals(type.getSimpleName()) && m.isAnnotationPresent(GetMapping.class));
                if (rule == null && !exempt) {
                    unguarded.add(name);
                }
                if (rule != null) {
                    Matcher codes = CODE.matcher(rule.value());
                    while (codes.find()) {
                        if (LEGACY.contains(codes.group(1))) {
                            legacy.add(name + " -> " + codes.group(1));
                        }
                    }
                }
            }
        }
        assertThat(endpoints).isGreaterThan(150);
        assertThat(unguarded).as("endpoints without @PreAuthorize").isEmpty();
        assertThat(legacy).as("checks using retired legacy codes").isEmpty();
    }
}
