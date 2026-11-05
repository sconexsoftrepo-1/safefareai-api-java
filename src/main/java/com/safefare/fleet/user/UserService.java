package com.safefare.fleet.user;

import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.auth.AuthService;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.role.Role;
import com.safefare.fleet.role.RoleRepository;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.security.PasswordPolicy;
import com.safefare.fleet.security.PermissionResolver;
import com.safefare.fleet.user.UserDtos.CreateUserRequest;
import com.safefare.fleet.user.UserDtos.UpdateUserRequest;
import com.safefare.fleet.user.UserDtos.UserDetailDto;
import com.safefare.fleet.user.UserDtos.UserSummaryDto;
import com.safefare.fleet.user.UserDtos.UserTreeNode;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Local application users (Safe-Fare is the source of truth; no vendor calls). Scope: the actor's tenant (for the
 * Safe-Fare Admin: the selected tenant). A user's role is a global role; what it allows is that tenant's role
 * permissions.
 * Rules: no privilege escalation (neither assigning nor changing a user with permissions the actor lacks),
 * no self role/status change or self delete, parent in same tenant
 * without cycles, contact (email or phone) always present.
 */
@Service
public class UserService {

    private static final Map<String, String> SORTS = Map.of(
            "displayName", "displayName", "email", "email", "createdAt", "createdAt", "lastLoginAt", "lastLoginAt");

    private final UserRepository users;
    private final RoleRepository roles;
    private final PasswordEncoder passwordEncoder;
    private final AuthService auth;
    private final AuditService audit;
    private final PermissionResolver resolver;

    public UserService(UserRepository users, RoleRepository roles, PasswordEncoder passwordEncoder, AuthService auth,
                       AuditService audit, PermissionResolver resolver) {
        this.users = users;
        this.roles = roles;
        this.passwordEncoder = passwordEncoder;
        this.auth = auth;
        this.audit = audit;
        this.resolver = resolver;
    }

    @Transactional(readOnly = true)
    public Page<UserSummaryDto> list(AuthPrincipal actor, String keyword, String status, Long roleId, Long parentUserId,
                                     int pageNumber, int pageSize, String sort) {
        String like = keyword == null || keyword.isBlank() ? null : "%" + keyword.trim().toLowerCase() + "%";
        Sort order = PageRequests.sort(sort, SORTS, Sort.by("displayName"));
        Instant now = Times.now();
        return users.search(actor.tenantId(), like, status, roleId, parentUserId,
                        PageRequests.of(pageNumber, pageSize, order))
                .map(u -> UserSummaryDto.of(u, now));
    }

    @Transactional(readOnly = true)
    public List<UserTreeNode> tree(AuthPrincipal actor) {
        List<User> all = users.findAllActive(actor.tenantId());
        Map<Long, UserTreeNode> nodes = new LinkedHashMap<>();
        all.forEach(u -> nodes.put(u.getId(), new UserTreeNode(u)));
        List<UserTreeNode> roots = new ArrayList<>();
        for (User u : all) {
            UserTreeNode parent = u.getParentUserId() == null ? null : nodes.get(u.getParentUserId());
            (parent == null ? roots : parent.children()).add(nodes.get(u.getId()));
        }
        return roots;
    }

    @Transactional(readOnly = true)
    public UserDetailDto get(AuthPrincipal actor, long id) {
        return UserDetailDto.of(load(actor, id), Times.now());
    }

    @Transactional
    public UserDetailDto create(AuthPrincipal actor, CreateUserRequest req) {
        String email = blankToNull(req.email());
        String phone = blankToNull(req.phone());
        requireContact(email, phone);
        PasswordPolicy.check(req.password(), email, phone);
        Role role = assignableRole(actor, req.roleId());
        // The Safe-Fare Admin is not a user of the tenant, so it cannot be the parent.
        Long parentId = req.parentUserId() != null ? req.parentUserId() : actor.isPlatform() ? null : actor.userId();
        if (parentId != null) {
            load(actor, parentId);
        }

        User user = new User(actor.tenantId(), req.displayName().trim(), role);
        user.setEmail(email);
        user.setPhone(phone);
        user.setParentUserId(parentId);
        user.setLocale(req.locale() == null ? "en" : req.locale());
        user.setTimezone(req.timezone());
        user.setPasswordHash(passwordEncoder.encode(req.password()));
        users.saveAndFlush(user);
        audit.record(actor.tenantId(), actor.userId(), "USER_CREATE", "USER", user.getId(), null, snapshot(user));
        return UserDetailDto.of(user, Times.now());
    }

    @Transactional
    public UserDetailDto update(AuthPrincipal actor, long id, UpdateUserRequest req) {
        User user = loadManageable(actor, id);
        Map<String, Object> before = snapshot(user);
        String email = blankToNull(req.email());
        String phone = blankToNull(req.phone());
        requireContact(email, phone);
        if (!Objects.equals(user.getRole().getId(), req.roleId())) {
            if (user.getId() == actor.userId()) {
                throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "You cannot change your own role");
            }
            user.setRole(assignableRole(actor, req.roleId()));
            resolver.invalidateUser(user.getId());
        }
        if (!Objects.equals(user.getParentUserId(), req.parentUserId())) {
            validateParent(actor, user, req.parentUserId());
            user.setParentUserId(req.parentUserId());
        }
        user.setDisplayName(req.displayName().trim());
        user.setEmail(email);
        user.setPhone(phone);
        if (req.locale() != null) {
            user.setLocale(req.locale());
        }
        user.setTimezone(req.timezone());
        users.flush();
        audit.record(actor.tenantId(), actor.userId(), "USER_UPDATE", "USER", user.getId(), before, snapshot(user));
        return UserDetailDto.of(user, Times.now());
    }

    @Transactional
    public UserDetailDto setStatus(AuthPrincipal actor, long id, String status) {
        User user = loadManageable(actor, id);
        notSelf(actor, user, "You cannot change your own status");
        user.setStatus(status);
        users.flush();
        resolver.invalidateUser(user.getId());
        if (User.DISABLED.equals(status)) {
            auth.revokeAll(user.getId(), null);
        }
        audit.record(actor.tenantId(), actor.userId(), "USER_STATUS", "USER", user.getId(), null, Map.of("status", status));
        return UserDetailDto.of(user, Times.now());
    }

    @Transactional
    public void resetPassword(AuthPrincipal actor, long id, String newPassword) {
        User user = loadManageable(actor, id);
        PasswordPolicy.check(newPassword, user.getEmail(), user.getPhone());
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        user.unlock();
        auth.revokeAll(user.getId(), null);
        audit.record(actor.tenantId(), actor.userId(), "USER_PASSWORD_RESET", "USER", user.getId(), null, null);
    }

    @Transactional
    public UserDetailDto unlock(AuthPrincipal actor, long id) {
        User user = loadManageable(actor, id);
        user.unlock();
        audit.record(actor.tenantId(), actor.userId(), "USER_UNLOCK", "USER", user.getId(), null, null);
        return UserDetailDto.of(user, Times.now());
    }

    /** Soft delete: the row stays because drivers, alarm actions and commands reference users. */
    @Transactional
    public void delete(AuthPrincipal actor, long id) {
        User user = loadManageable(actor, id);
        notSelf(actor, user, "You cannot delete yourself");
        if (users.countChildren(actor.tenantId(), user.getId()) > 0) {
            throw new ApiException(ErrorCode.USER_HAS_SUBUSERS);
        }
        user.softDelete(Times.now());
        users.flush();
        resolver.invalidateUser(user.getId());
        auth.revokeAll(user.getId(), null);
        audit.record(actor.tenantId(), actor.userId(), "USER_DELETE", "USER", user.getId(), snapshot(user), null);
    }

    User load(AuthPrincipal actor, long id) {
        return users.findActive(actor.tenantId(), id).orElseThrow(() -> ApiException.notFound("User"));
    }

    /** The caller's own account (tenant user or Safe-Fare Admin). */
    User loadSelf(AuthPrincipal actor) {
        return users.findActiveById(actor.userId())
                .filter(u -> Objects.equals(u.getTenantId(), actor.homeTenantId()))
                .orElseThrow(() -> ApiException.notFound("User"));
    }

    /** Loads a user the actor may change: one whose role (in this tenant) has no permission the actor lacks. */
    private User loadManageable(AuthPrincipal actor, long id) {
        User user = load(actor, id);
        if (!actor.permissions().containsAll(rolePermissions(actor, user.getRole()))) {
            throw ApiException.forbidden("You cannot change a user whose role has permissions you do not hold");
        }
        return user;
    }

    /** The actor may only assign a role whose permissions in this tenant are a subset of the actor's own. */
    private Role assignableRole(AuthPrincipal actor, Long roleId) {
        Role role = roles.findById(roleId)
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_REFERENCE, "Role does not exist"));
        if (!actor.permissions().containsAll(rolePermissions(actor, role))) {
            throw ApiException.forbidden("You cannot assign a role with permissions you do not hold");
        }
        return role;
    }

    private Set<String> rolePermissions(AuthPrincipal actor, Role role) {
        return resolver.tenantRolePermissions(actor.tenantId(), role.getId(), role.getCode());
    }

    private void validateParent(AuthPrincipal actor, User user, Long parentId) {
        if (parentId == null) {
            return;
        }
        Set<Long> seen = new HashSet<>();
        Long current = parentId;
        while (current != null) {
            if (current.equals(user.getId()) || !seen.add(current)) {
                throw new ApiException(ErrorCode.INVALID_PARENT, "Parent would create a cycle");
            }
            User parent = users.findActive(actor.tenantId(), current)
                    .orElseThrow(() -> new ApiException(ErrorCode.INVALID_PARENT, "Parent user does not exist"));
            current = parent.getParentUserId();
        }
    }

    private static void notSelf(AuthPrincipal actor, User user, String message) {
        if (user.getId() == actor.userId()) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, message);
        }
    }

    static void requireContact(String email, String phone) {
        if (email == null && phone == null) {
            throw new ApiException(ErrorCode.CONTACT_REQUIRED);
        }
    }

    static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static Map<String, Object> snapshot(User u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("displayName", u.getDisplayName());
        m.put("email", u.getEmail());
        m.put("phone", u.getPhone());
        m.put("roleCode", u.getRole().getCode());
        m.put("parentUserId", u.getParentUserId());
        m.put("status", u.getStatus());
        return m;
    }
}
