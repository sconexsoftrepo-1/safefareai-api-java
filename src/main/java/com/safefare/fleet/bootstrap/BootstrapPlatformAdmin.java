package com.safefare.fleet.bootstrap;

import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.role.Role;
import com.safefare.fleet.role.RoleRepository;
import com.safefare.fleet.security.PasswordPolicy;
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

import java.util.List;

/**
 * One-time provisioning of the Safe-Fare Admin's password (FLEET_BOOTSTRAP_PLATFORM_ADMIN_ENABLED=true).
 * Migration V10 creates the Safe-Fare Admin (tenant_id NULL, role ADMIN) without a password. This sets the password
 * (and optionally the e-mail) only while no password is set, so it never overwrites a password chosen later.
 * If no platform user exists (new database without V10 data), it creates one. Never logs the password.
 */
@Component
@ConditionalOnProperty(prefix = "fleet.bootstrap.platform-admin", name = "enabled", havingValue = "true")
public class BootstrapPlatformAdmin implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BootstrapPlatformAdmin.class);

    private final UserRepository users;
    private final RoleRepository roles;
    private final PasswordEncoder passwordEncoder;
    private final AuditService audit;
    private final String email;
    private final String password;

    public BootstrapPlatformAdmin(UserRepository users, RoleRepository roles, PasswordEncoder passwordEncoder,
                                  AuditService audit,
                                  @Value("${fleet.bootstrap.platform-admin.email:}") String email,
                                  @Value("${fleet.bootstrap.platform-admin.password:}") String password) {
        this.users = users;
        this.roles = roles;
        this.passwordEncoder = passwordEncoder;
        this.audit = audit;
        this.email = email;
        this.password = password;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        List<User> platform = users.findPlatformUsers();
        if (platform.size() > 1) {
            throw new IllegalStateException("More than one Safe-Fare Admin exists; expected exactly one");
        }
        User admin;
        if (platform.isEmpty()) {
            if (email == null || email.isBlank()) {
                throw new IllegalStateException("FLEET_BOOTSTRAP_PLATFORM_ADMIN_EMAIL is required to create the Safe-Fare Admin");
            }
            Role role = roles.findByCode(Role.ADMIN).orElseThrow(() -> new IllegalStateException("Role ADMIN does not exist"));
            admin = new User(null, "Safe-Fare Admin", role);
            admin.setEmail(email.trim());
        } else {
            admin = platform.get(0);
            if (admin.getPasswordHash() != null) {
                log.info("Platform admin bootstrap skipped: the Safe-Fare Admin already has a password");
                return;
            }
            if (email != null && !email.isBlank()) {
                admin.setEmail(email.trim());
            }
        }
        PasswordPolicy.check(password, admin.getEmail(), admin.getPhone());
        admin.setPasswordHash(passwordEncoder.encode(password));
        users.save(admin);
        audit.record(null, null, "BOOTSTRAP_PLATFORM_ADMIN", "USER", admin.getId(), null, null);
        log.warn("Bootstrap set the Safe-Fare Admin password (user {}). Disable FLEET_BOOTSTRAP_PLATFORM_ADMIN_ENABLED now.",
                admin.getId());
    }
}
