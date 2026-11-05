package com.safefare.fleet.vendor;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VendorSupportTest {

    private final VendorTimes utc = new VendorTimes(ZoneOffset.UTC);

    @Test
    void parsesDocumentedFormatsInConfiguredZone() {
        assertThat(utc.parse("2023-10-25 10:04:52")).isEqualTo(Instant.parse("2023-10-25T10:04:52Z"));
        assertThat(utc.parse("2023-10-18")).isEqualTo(Instant.parse("2023-10-18T00:00:00Z"));
        assertThat(new VendorTimes(ZoneId.of("Asia/Shanghai")).parse("2023-10-25 10:04:52"))
                .isEqualTo(Instant.parse("2023-10-25T02:04:52Z"));
    }

    @Test
    void ambiguousOrMissingValuesAreNotGuessed() {
        assertThat(utc.parse("Tue Oct 24 17:36:49 CST 2023")).isNull();
        assertThat(utc.parse("-")).isNull();
        assertThat(utc.parse("")).isNull();
        assertThat(utc.parse(null)).isNull();
        assertThat(utc.parse("2023-13-45 99:00:00")).isNull();
    }

    @Test
    void formatsQueryTimes() {
        assertThat(utc.format(Instant.parse("2026-10-24T08:15:30.123Z"))).isEqualTo("2026-10-24 08:15:30");
    }

    @Test
    void resolvesSecretFromEnvironmentReferenceOnly() {
        VendorAccountRepository repo = mock(VendorAccountRepository.class);
        VendorAccount account = mock(VendorAccount.class);
        when(account.getBaseUrl()).thenReturn("https://y.gpstracktech.com/api");
        when(account.getApiVersion()).thenReturn("1.0");
        when(repo.findByTenantIdAndStatus(1L, VendorAccount.ACTIVE)).thenReturn(List.of(account));
        Map<String, String> env = Map.of("GPS_KEY_T1", "abc");
        VendorCredentialResolver resolver = new VendorCredentialResolver(repo, props(true), env::get);

        when(account.getSecretRef()).thenReturn("env:GPS_KEY_T1");
        assertThat(resolver.resolve(1)).hasValueSatisfying(c -> assertThat(c.key()).isEqualTo("abc"));

        when(account.getSecretRef()).thenReturn("env:MISSING");
        assertThat(resolver.resolve(1)).isEmpty();

        when(account.getSecretRef()).thenReturn("demo/safefare/vendor-01");
        assertThat(resolver.resolve(1)).isEmpty();
    }

    @Test
    void ambiguousOrDisabledAccountsAreNotConfigured() {
        VendorAccountRepository repo = mock(VendorAccountRepository.class);
        when(repo.findByTenantIdAndStatus(1L, VendorAccount.ACTIVE))
                .thenReturn(List.of(mock(VendorAccount.class), mock(VendorAccount.class)));
        assertThat(new VendorCredentialResolver(repo, props(true), k -> "x").resolve(1)).isEmpty();
        assertThat(new VendorCredentialResolver(repo, props(false), k -> "x").resolve(1)).isEmpty();
    }

    private static VendorProperties props(boolean enabled) {
        return new VendorProperties(enabled, "1.0", "en", Duration.ofSeconds(5), Duration.ofSeconds(15), "UTC", 100,
                Duration.ofDays(7), 100);
    }
}
