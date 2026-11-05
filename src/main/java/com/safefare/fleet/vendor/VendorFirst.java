package com.safefare.fleet.vendor;

import com.safefare.fleet.common.api.DataSourceInfo;
import com.safefare.fleet.common.api.DataSourceInfo.FallbackReason;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Vendor-first read policy, applied identically by every vendor-backed GET:
 * <ol>
 *   <li>Vendor success with data: upsert in one transaction, return it (source VENDOR). If storing fails
 *       the vendor data is still returned, with {@code persisted=false}.</li>
 *   <li>Vendor success but empty: return matching local data marked LOCAL/VENDOR_EMPTY; when there is
 *       none, return the (empty) vendor result with the message "No data from vendor".</li>
 *   <li>Transient failure (not configured, network, timeout, HTTP 5xx, codes 500/503/505, invalid body):
 *       return local data marked LOCAL with the reason; when there is none, fail with DATA_UNAVAILABLE.
 *       Records not linked to the vendor return their local data even when it is empty.</li>
 *   <li>Anything else (HTTP 4xx, codes 400/401/504, unknown codes): error, no fallback.</li>
 * </ol>
 * Local data never includes records whose deletion was confirmed (soft-deleted rows are excluded by the
 * local queries).
 */
@Component
public class VendorFirst {

    private static final Logger log = LoggerFactory.getLogger(VendorFirst.class);

    /** Local data for a fallback. {@code empty} decides whether anything can be served. */
    public record Local<T>(T data, boolean empty, Instant syncedAt) {
        public static <T> Local<T> of(T data, boolean empty, Instant syncedAt) {
            return new Local<>(data, empty, syncedAt);
        }
    }

    private final TransactionTemplate tx;

    public VendorFirst(TransactionTemplate tx) {
        this.tx = tx;
    }

    /**
     * @param persistAndMap upsert vendor data and map the stored rows (runs in a transaction)
     * @param mapOnly       map vendor data without local identifiers (used when storing fails)
     * @param local         query previously synchronized local data
     */
    public <V, T> Sourced<T> read(VendorResult<V> vendor, Predicate<V> isEmpty, Function<V, T> persistAndMap,
                                  Function<V, T> mapOnly, Supplier<Local<T>> local) {
        if (vendor.isSuccess()) {
            V data = vendor.data();
            if (data != null && !isEmpty.test(data)) {
                try {
                    return new Sourced<>(tx.execute(s -> persistAndMap.apply(data)), vendor.total(), DataSourceInfo.vendor(true));
                } catch (ApiException e) {
                    throw e;
                } catch (RuntimeException e) {
                    log.error("Storing vendor data failed; returning vendor data without persisting", e);
                    return new Sourced<>(mapOnly.apply(data), vendor.total(), DataSourceInfo.vendor(false));
                }
            }
            Local<T> stored = local.get();
            if (!stored.empty()) {
                return new Sourced<>(stored.data(), null, DataSourceInfo.local(FallbackReason.VENDOR_EMPTY, stored.syncedAt()));
            }
            return new Sourced<>(data == null ? stored.data() : mapOnly.apply(data), vendor.total(), DataSourceInfo.vendorEmpty());
        }
        if (vendor.status().fallbackAllowed()) {
            Local<T> stored = local.get();
            // Nothing was asked of the vendor for unlinked records, so "no local data" is a valid empty answer.
            if (stored.empty() && vendor.status() != VendorStatus.NOT_LINKED) {
                throw new ApiException(ErrorCode.DATA_UNAVAILABLE);
            }
            return new Sourced<>(stored.data(), null, DataSourceInfo.local(vendor.status().fallbackReason(), stored.syncedAt()));
        }
        throw VendorErrors.forRead(vendor);
    }

    /** Requires a vendor write to have succeeded; otherwise throws without any local change. */
    public static <T> T requireWriteSuccess(VendorResult<T> result) {
        if (!result.isSuccess()) {
            throw VendorErrors.forWrite(result);
        }
        return result.data();
    }
}
