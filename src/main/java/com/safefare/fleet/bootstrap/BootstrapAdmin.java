package com.safefare.fleet.bootstrap;

import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.role.Role;
import com.safefare.fleet.role.RoleRepository;
import com.safefare.fleet.security.PasswordPolicy;
import com.safefare.fleet.tenant.Tenant;
import com.safefare.fleet.tenant.TenantRepository;
import com.safefare.fleet.user.User;
import com.safefare.fleet.user.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

/**
 * One-time provisioning of the first administrator (FLEET_BOOTSTRAP_ENABLED=true). Creates the tenant if
 * missing and one user with the configured role, but only when no active user holds that role yet.
 * Never logs the password. Disable again after the first run.
 */
@Component
@ConditionalOnProperty(prefix = "fleet.bootstrap", name = "enabled", havingValue = "true")
public class BootstrapAdmin implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BootstrapAdmin.class);

    private final TenantRepository tenants;
    private final UserRepository users;
    private final RoleRepository roles;
    private final PasswordEncoder passwordEncoder;
    private final AuditService audit;
    private final String tenantCode;
    private final String tenantName;
    private final String roleCode;
    private final String email;
    private final String password;

    public BootstrapAdmin(TenantRepository tenants, UserRepository users, RoleRepository roles,
                          PasswordEncoder passwordEncoder, AuditService audit,
                          @Value("${fleet.bootstrap.tenant-code}") String tenantCode,
                          @Value("${fleet.bootstrap.tenant-name}") String tenantName,
                          @Value("${fleet.bootstrap.role-code}") String roleCode,
                          @Value("${fleet.bootstrap.email}") String email,
                          @Value("${fleet.bootstrap.password}") String password) {
        this.tenants = tenants;
        this.users = users;
        this.roles = roles;
        this.passwordEncoder = passwordEncoder;
        this.audit = audit;
        this.tenantCode = tenantCode;
        this.tenantName = tenantName;
        this.roleCode = roleCode;
        this.email = email;
        this.password = password;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (email == null || email.isBlank()) {
            throw new IllegalStateException("FLEET_BOOTSTRAP_EMAIL is required when bootstrap is enabled");
        }
        PasswordPolicy.check(password, email, null);
        Role role = roles.findByCode(roleCode)
                .orElseThrow(() -> new IllegalStateException("Bootstrap role " + roleCode + " does not exist"));
        if (users.countActiveWithRole(roleCode) > 0) {
            log.info("Bootstrap skipped: an active {} user already exists", roleCode);
            return;
        }
        Tenant tenant = tenants.findByCode(tenantCode).orElseGet(() -> tenants.save(
                new Tenant(tenantCode, tenantName, tenantCode.toLowerCase(Locale.ROOT) + "/")));
        User admin = new User(tenant.getId(), "Administrator", role);
        admin.setEmail(email.trim());
        admin.setPasswordHash(passwordEncoder.encode(password));
        users.save(admin);
        audit.record(tenant.getId(), null, "BOOTSTRAP_ADMIN", "USER", admin.getId(), null, null);
        log.warn("Bootstrap created {} user {} in tenant {}. Disable FLEET_BOOTSTRAP_ENABLED now.",
                roleCode, admin.getId(), tenantCode);
    }
}
