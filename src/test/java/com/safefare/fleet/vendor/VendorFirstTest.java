package com.safefare.fleet.vendor;

import com.safefare.fleet.common.api.DataSourceInfo;
import com.safefare.fleet.common.api.DataSourceInfo.FallbackReason;
import com.safefare.fleet.common.api.DataSourceInfo.Source;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.vendor.VendorFirst.Local;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VendorFirstTest {

    private static final Instant SYNCED = Instant.parse("2026-10-24T08:00:00Z");

    private final VendorFirst vendorFirst = new VendorFirst(new TransactionTemplate() {
        @Override
        public <T> T execute(TransactionCallback<T> action) {
            return action.doInTransaction(null);
        }
    });

    private final AtomicInteger persisted = new AtomicInteger();
    private final AtomicInteger localCalls = new AtomicInteger();

    private Sourced<List<String>> read(VendorResult<List<String>> vendor, List<String> local) {
        return vendorFirst.read(vendor, List::isEmpty,
                data -> {
                    persisted.incrementAndGet();
                    return data.stream().map(s -> "stored:" + s).toList();
                },
                data -> data.stream().map(s -> "vendor:" + s).toList(),
                localSupplier(local));
    }

    private Supplier<Local<List<String>>> localSupplier(List<String> local) {
        return () -> {
            localCalls.incrementAndGet();
            return Local.of(local, local.isEmpty(), SYNCED);
        };
    }

    @Test
    void vendorDataIsPersistedAndReturned() {
        Sourced<List<String>> r = read(VendorResult.success(List.of("a"), 1L), List.of("old"));
        assertThat(r.data()).containsExactly("stored:a");
        assertThat(r.info().source()).isEqualTo(Source.VENDOR);
        assertThat(r.info().persisted()).isTrue();
        assertThat(r.total()).isEqualTo(1L);
        assertThat(localCalls).hasValue(0);
    }

    @Test
    void storageFailureStillReturnsVendorDataMarkedNotPersisted() {
        Sourced<List<String>> r = vendorFirst.read(VendorResult.success(List.of("a"), null), List::isEmpty,
                data -> { throw new IllegalStateException("db down"); },
                data -> data.stream().map(s -> "vendor:" + s).toList(),
                localSupplier(List.of()));
        assertThat(r.data()).containsExactly("vendor:a");
        assertThat(r.info().source()).isEqualTo(Source.VENDOR);
        assertThat(r.info().persisted()).isFalse();
    }

    @Test
    void emptyVendorResultServesLocalDataMarkedStale() {
        Sourced<List<String>> r = read(VendorResult.success(List.of(), null), List.of("old"));
        assertThat(r.data()).containsExactly("old");
        assertThat(r.info().source()).isEqualTo(Source.LOCAL);
        assertThat(r.info().stale()).isTrue();
        assertThat(r.info().fallbackReason()).isEqualTo(FallbackReason.VENDOR_EMPTY);
        assertThat(r.info().syncedAt()).isEqualTo(SYNCED);
        assertThat(persisted).hasValue(0);
    }

    @Test
    void emptyVendorResultWithoutLocalDataReturnsEmptyVendorResult() {
        Sourced<List<String>> r = read(VendorResult.success(List.of(), null), List.of());
        assertThat(r.data()).isEmpty();
        assertThat(r.info().source()).isEqualTo(Source.VENDOR);
        assertThat(r.info().fallbackReason()).isEqualTo(FallbackReason.VENDOR_EMPTY);
        assertThat(r.info().message()).isEqualTo(DataSourceInfo.NO_VENDOR_DATA);
    }

    @Test
    void transientFailuresFallBackToLocalData() {
        for (VendorStatus status : List.of(VendorStatus.NETWORK_ERROR, VendorStatus.TIMEOUT, VendorStatus.HTTP_SERVER_ERROR,
                VendorStatus.RATE_LIMITED, VendorStatus.VENDOR_FAILURE, VendorStatus.VENDOR_TIMEOUT,
                VendorStatus.INVALID_RESPONSE, VendorStatus.NOT_CONFIGURED, VendorStatus.NOT_LINKED)) {
            Sourced<List<String>> r = read(VendorResult.failure(status, null, null, null, true), List.of("old"));
            assertThat(r.data()).as(status.name()).containsExactly("old");
            assertThat(r.info().source()).isEqualTo(Source.LOCAL);
            assertThat(r.info().fallbackReason()).isEqualTo(status.fallbackReason());
        }
    }

    @Test
    void transientFailureWithoutLocalDataIsExplicitlyUnavailable() {
        assertThatThrownBy(() -> read(VendorResult.failure(VendorStatus.TIMEOUT, null, null, null, true), List.of()))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.DATA_UNAVAILABLE));
    }

    @Test
    void clientAuthAndValidationErrorsNeverFallBack() {
        assertNoFallback(VendorResult.failure(VendorStatus.HTTP_CLIENT_ERROR, 400, null, null, true), ErrorCode.VENDOR_REQUEST_REJECTED);
        assertNoFallback(VendorResult.failure(VendorStatus.HTTP_CLIENT_ERROR, 403, null, null, true), ErrorCode.VENDOR_AUTH_FAILED);
        assertNoFallback(VendorResult.failure(VendorStatus.HTTP_CLIENT_ERROR, 404, null, null, true), ErrorCode.NOT_FOUND);
        assertNoFallback(VendorResult.failure(VendorStatus.BAD_REQUEST, 200, 400, null, true), ErrorCode.VENDOR_REQUEST_REJECTED);
        assertNoFallback(VendorResult.failure(VendorStatus.AUTH_FAILED, 200, 504, null, true), ErrorCode.VENDOR_AUTH_FAILED);
        assertNoFallback(VendorResult.failure(VendorStatus.PERMISSION_DENIED, 200, 401, null, true), ErrorCode.VENDOR_PERMISSION_DENIED);
        assertNoFallback(VendorResult.failure(VendorStatus.UNKNOWN_CODE, 200, 999, null, true), ErrorCode.VENDOR_RESPONSE_INVALID);
        assertThat(localCalls).hasValue(0);
    }

    private void assertNoFallback(VendorResult<List<String>> vendor, ErrorCode expected) {
        assertThatThrownBy(() -> read(vendor, List.of("old")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.errorCode()).isEqualTo(expected));
    }

    @Test
    void writeFailuresDistinguishNotAppliedFromUnknownOutcome() {
        assertWrite(VendorResult.notConfigured(), ErrorCode.VENDOR_NOT_CONFIGURED);
        assertWrite(VendorResult.failure(VendorStatus.NETWORK_ERROR, null, null, null, false), ErrorCode.VENDOR_UNAVAILABLE);
        assertWrite(VendorResult.failure(VendorStatus.NETWORK_ERROR, null, null, null, true), ErrorCode.VENDOR_OUTCOME_UNKNOWN);
        assertWrite(VendorResult.failure(VendorStatus.TIMEOUT, null, null, null, true), ErrorCode.VENDOR_OUTCOME_UNKNOWN);
        assertWrite(VendorResult.failure(VendorStatus.HTTP_SERVER_ERROR, 502, null, null, true), ErrorCode.VENDOR_OUTCOME_UNKNOWN);
        assertWrite(VendorResult.failure(VendorStatus.VENDOR_TIMEOUT, 200, 505, null, true), ErrorCode.VENDOR_OUTCOME_UNKNOWN);
        assertWrite(VendorResult.failure(VendorStatus.RATE_LIMITED, 200, 503, null, true), ErrorCode.VENDOR_UNAVAILABLE);
        assertWrite(VendorResult.failure(VendorStatus.BAD_REQUEST, 200, 400, null, true), ErrorCode.VENDOR_REQUEST_REJECTED);
        assertWrite(VendorResult.failure(VendorStatus.AUTH_FAILED, 200, 504, null, true), ErrorCode.VENDOR_AUTH_FAILED);
        assertThat(VendorFirst.requireWriteSuccess(VendorResult.success("ok", null))).isEqualTo("ok");
    }

    private static void assertWrite(VendorResult<?> result, ErrorCode expected) {
        assertThatThrownBy(() -> VendorFirst.requireWriteSuccess(result))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.errorCode()).isEqualTo(expected));
    }
}
