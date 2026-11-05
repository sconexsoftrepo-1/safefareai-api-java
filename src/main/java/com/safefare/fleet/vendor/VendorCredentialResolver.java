package com.safefare.fleet.vendor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Finds the active vendor account of a tenant and resolves its secret. Returns empty (vendor "not
 * configured") when there is no active account or the secret cannot be resolved; callers then fall back
 * to local data for reads and refuse writes.
 */
@Component
public class VendorCredentialResolver {

    private static final Logger log = LoggerFactory.getLogger(VendorCredentialResolver.class);
    private static final String ENV_PREFIX = "env:";

    private final VendorAccountRepository accounts;
    private final VendorProperties properties;
    private final Function<String, String> environment;

    @Autowired
    public VendorCredentialResolver(VendorAccountRepository accounts, VendorProperties properties) {
        this(accounts, properties, System::getenv);
    }

    VendorCredentialResolver(VendorAccountRepository accounts, VendorProperties properties,
                             Function<String, String> environment) {
        this.accounts = accounts;
        this.properties = properties;
        this.environment = environment;
    }

    @Transactional(readOnly = true)
    public Optional<VendorCredentials> resolve(long tenantId) {
        if (!properties.enabled()) {
            return Optional.empty();
        }
        List<VendorAccount> active = accounts.findByTenantIdAndStatus(tenantId, VendorAccount.ACTIVE);
        if (active.size() != 1) {
            if (active.size() > 1) {
                log.error("Tenant {} has {} active vendor accounts; vendor calls disabled", tenantId, active.size());
            }
            return Optional.empty();
        }
        VendorAccount account = active.get(0);
        String ref = account.getSecretRef();
        if (ref == null || !ref.startsWith(ENV_PREFIX)) {
            log.debug("Vendor account {} has an unsupported secret_ref; treating vendor as not configured", account.getId());
            return Optional.empty();
        }
        String key = environment.apply(ref.substring(ENV_PREFIX.length()));
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new VendorCredentials(account.getBaseUrl(), account.getApiVersion(), key.trim()));
    }
}
