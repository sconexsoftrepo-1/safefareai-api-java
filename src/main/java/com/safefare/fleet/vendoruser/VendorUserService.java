package com.safefare.fleet.vendoruser;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorFirst;
import com.safefare.fleet.vendor.VendorFirst.Local;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.dto.VendorDtos;
import com.safefare.fleet.vendoruser.VendorUserRepository.Row;
import com.safefare.fleet.vendoruser.VendorUserRepository.Values;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Vendor platform accounts (6.1-6.6). The API key belongs to one vendor user (the key owner, 6.6); its
 * sub-users own groups and devices on the vendor side. Reads are vendor-first with local fallback; writes
 * change local data only after vendor success. Passwords are forwarded to the vendor and never stored.
 */
@Service
public class VendorUserService {

    public record VendorUserDto(Long id, Long vendorUserId, Long parentVendorUserId, String userName, String name,
                                String email, String phone, String whiteIp, String remark, boolean keyOwner,
                                Instant syncedAt, List<VendorUserDto> children) {
    }

    public record CreateRequest(@NotBlank @Size(max = 100) String userName,
                                @NotBlank @Pattern(regexp = "^(?=.*[A-Za-z])(?=.*[0-9])[A-Za-z0-9]{6,12}$",
                                        message = "6-12 letters and digits, with at least one of each") String password,
                                @Email @Size(max = 320) String email,
                                @Pattern(regexp = "^[+0-9 ()-]{5,30}$") String phone,
                                Long parentId) {
    }

    public record UpdateRequest(@NotBlank @Size(max = 100) String userName,
                                @Email @Size(max = 320) String email,
                                @Pattern(regexp = "^([+0-9 ()-]{5,30})?$") String phone) {
    }

    private static final TypeReference<List<VendorDtos.VendorUserNode>> TREE = new TypeReference<>() { };
    private static final TypeReference<VendorDtos.VendorUser> USER = new TypeReference<>() { };
    private static final TypeReference<VendorDtos.CurrentUser> CURRENT = new TypeReference<>() { };
    private static final TypeReference<Object> NONE = new TypeReference<>() { };

    private final VendorClient vendor;
    private final VendorFirst vendorFirst;
    private final VendorUserRepository users;
    private final TransactionTemplate tx;
    private final AuditService audit;

    public VendorUserService(VendorClient vendor, VendorFirst vendorFirst, VendorUserRepository users,
                             TransactionTemplate tx, AuditService audit) {
        this.vendor = vendor;
        this.vendorFirst = vendorFirst;
        this.users = users;
        this.tx = tx;
        this.audit = audit;
    }

    /** 6.4 GET /user/getUserTree. The tree is complete, so users it no longer contains are soft-deleted. */
    public Sourced<List<VendorUserDto>> tree(long tenantId) {
        VendorResult<List<VendorDtos.VendorUserNode>> result = vendor.get(tenantId, "/user/getUserTree", Map.of(), TREE);
        return vendorFirst.read(result, List::isEmpty,
                nodes -> {
                    Set<Long> seen = new HashSet<>();
                    nodes.forEach(n -> store(tenantId, n, seen));
                    users.softDeleteMissing(tenantId, seen);
                    return tree(users.findActive(tenantId));
                },
                nodes -> nodes.stream().map(VendorUserService::unsaved).toList(),
                () -> {
                    List<Row> rows = users.findActive(tenantId);
                    return Local.of(tree(rows), rows.isEmpty(),
                            rows.stream().map(Row::syncedAt).filter(t -> t != null).max(Comparator.naturalOrder()).orElse(null));
                });
    }

    /** 6.6 GET /user/getCurrentUser (the API key owner). */
    public Sourced<VendorUserDto> current(long tenantId) {
        VendorResult<VendorDtos.CurrentUser> result = vendor.get(tenantId, "/user/getCurrentUser", Map.of(), CURRENT);
        return vendorFirst.read(result, u -> u.userId() == null,
                u -> {
                    users.upsert(tenantId, new Values(u.userId(), positive(u.parentId()), u.userName(), null, u.email(),
                            u.phone(), u.whiteIp(), u.remark(), null, true));
                    return dto(users.findByVendorId(tenantId, u.userId()).orElseThrow());
                },
                u -> new VendorUserDto(null, u.userId(), positive(u.parentId()), u.userName(), null, u.email(), u.phone(),
                        u.whiteIp(), u.remark(), true, null, List.of()),
                () -> users.findKeyOwner(tenantId).map(r -> Local.of(dto(r), false, r.syncedAt()))
                        .orElse(Local.of(null, true, null)));
    }

    /** 6.5 GET /user/getOne. */
    public Sourced<VendorUserDto> get(long tenantId, long id) {
        Row local = load(tenantId, id);
        VendorResult<VendorDtos.VendorUser> result = vendor.get(tenantId, "/user/getOne",
                Map.of("userId", local.vendorUserId()), USER);
        return vendorFirst.read(result, u -> u.userId() == null,
                u -> {
                    store(tenantId, u, local.keyOwner());
                    return dto(users.findByVendorId(tenantId, u.userId()).orElseThrow());
                },
                u -> new VendorUserDto(local.id(), u.userId(), u.parentId(), u.userName(), local.name(), u.email(),
                        u.phone(), u.whiteIp(), u.remark(), local.keyOwner(), null, List.of()),
                () -> Local.of(dto(local), false, local.syncedAt()));
    }

    /** 6.1 POST /user/addUser. The parent defaults to the key owner. */
    public VendorUserDto create(AuthPrincipal actor, CreateRequest req) {
        long tenantId = actor.tenantId();
        long parentVendorId = req.parentId() == null ? keyOwnerVendorUserId(tenantId) : load(tenantId, req.parentId()).vendorUserId();
        VendorDtos.VendorUser created = VendorFirst.requireWriteSuccess(vendor.post(tenantId, "/user/addUser",
                new VendorDtos.VendorUserCreate(req.userName().trim(), blankToNull(req.email()), req.password(),
                        blankToNull(req.phone()), parentVendorId), USER));
        if (created == null || created.userId() == null) {
            throw new ApiException(ErrorCode.VENDOR_RESPONSE_INVALID);
        }
        return tx.execute(s -> {
            store(tenantId, created, false);
            Row row = users.findByVendorId(tenantId, created.userId()).orElseThrow();
            audit.record(tenantId, actor.userId(), "VENDOR_USER_CREATE", "VENDOR_USER", row.id(), null,
                    Map.of("userName", req.userName(), "vendorUserId", created.userId(), "parentVendorUserId", parentVendorId));
            return dto(row);
        });
    }

    /** 6.2 POST /user/updateUser (the key owner itself may be modified). */
    public VendorUserDto update(AuthPrincipal actor, long id, UpdateRequest req) {
        long tenantId = actor.tenantId();
        Row local = load(tenantId, id);
        VendorDtos.VendorUser updated = VendorFirst.requireWriteSuccess(vendor.post(tenantId, "/user/updateUser",
                new VendorDtos.VendorUserUpdate(local.vendorUserId(), req.userName().trim(),
                        req.email() == null ? "" : req.email(), req.phone() == null ? "" : req.phone()), USER));
        return tx.execute(s -> {
            users.upsert(tenantId, new Values(local.vendorUserId(),
                    updated == null ? null : positive(updated.parentId()), req.userName().trim(), null,
                    req.email() == null ? "" : req.email(), req.phone() == null ? "" : req.phone(), null, null, null,
                    local.keyOwner()));
            Row row = users.findByVendorId(tenantId, local.vendorUserId()).orElseThrow();
            audit.record(tenantId, actor.userId(), "VENDOR_USER_UPDATE", "VENDOR_USER", id,
                    Map.of("userName", nullToEmpty(local.userName())), Map.of("userName", req.userName()));
            return dto(row);
        });
    }

    /**
     * 6.3 GET /user/delUser. The vendor also deletes the user's groups and vehicles, so explicit confirmation
     * is required. Local descendants are soft-deleted; devices disappear from the next device sync.
     */
    public void delete(AuthPrincipal actor, long id, boolean confirm) {
        long tenantId = actor.tenantId();
        Row local = load(tenantId, id);
        if (local.keyOwner()) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "The API key owner cannot be deleted");
        }
        if (!confirm) {
            throw new ApiException(ErrorCode.CONFIRMATION_REQUIRED,
                    "Deleting a vendor user also deletes its groups and vehicles at the vendor; repeat with confirm=true");
        }
        VendorFirst.requireWriteSuccess(vendor.get(tenantId, "/user/delUser", Map.of("userId", local.vendorUserId()), NONE));
        tx.executeWithoutResult(s -> {
            users.softDelete(tenantId, descendants(users.findActive(tenantId), local.vendorUserId()));
            audit.record(tenantId, actor.userId(), "VENDOR_USER_DELETE", "VENDOR_USER", id,
                    Map.of("vendorUserId", local.vendorUserId(), "userName", nullToEmpty(local.userName())), null);
        });
    }

    /** Vendor user id of the key owner: stored value, else 6.6. */
    public long keyOwnerVendorUserId(long tenantId) {
        return users.findKeyOwner(tenantId).map(Row::vendorUserId).orElseGet(() -> {
            VendorDtos.CurrentUser u = VendorFirst.requireWriteSuccess(
                    vendor.get(tenantId, "/user/getCurrentUser", Map.of(), CURRENT));
            if (u == null || u.userId() == null) {
                throw new ApiException(ErrorCode.VENDOR_RESPONSE_INVALID);
            }
            users.upsert(tenantId, new Values(u.userId(), positive(u.parentId()), u.userName(), null, u.email(),
                    u.phone(), u.whiteIp(), u.remark(), null, true));
            return u.userId();
        });
    }

    /** Vendor user id for a local vendor-user id, or the key owner when null. */
    public long vendorUserId(long tenantId, Long localId) {
        return localId == null ? keyOwnerVendorUserId(tenantId) : load(tenantId, localId).vendorUserId();
    }

    Row load(long tenantId, long id) {
        return users.findActive(tenantId, id).orElseThrow(() -> ApiException.notFound("Vendor user"));
    }

    // ---- storing and mapping ------------------------------------------------------------------------

    private void store(long tenantId, VendorDtos.VendorUserNode n, Set<Long> seen) {
        if (n.id() == null) {
            return;
        }
        seen.add(n.id());
        users.upsert(tenantId, new Values(n.id(), positive(n.parentId()), n.userName(), n.name(), n.email(), n.phone(),
                null, null, n.weight(), false));
        if (n.children() != null) {
            n.children().forEach(c -> store(tenantId, c, seen));
        }
    }

    private void store(long tenantId, VendorDtos.VendorUser u, boolean keyOwner) {
        users.upsert(tenantId, new Values(u.userId(), positive(u.parentId()), u.userName(), null, u.email(), u.phone(),
                u.whiteIp(), u.remark(), null, keyOwner));
    }

    /** Builds the hierarchy from flat rows; rows whose parent is not stored become roots. */
    static List<VendorUserDto> tree(List<Row> rows) {
        Map<Long, List<Row>> byParent = new LinkedHashMap<>();
        Set<Long> ids = new HashSet<>();
        rows.forEach(r -> ids.add(r.vendorUserId()));
        List<Row> roots = new ArrayList<>();
        for (Row r : rows) {
            if (r.parentVendorUserId() == null || !ids.contains(r.parentVendorUserId())) {
                roots.add(r);
            } else {
                byParent.computeIfAbsent(r.parentVendorUserId(), k -> new ArrayList<>()).add(r);
            }
        }
        return roots.stream().map(r -> node(r, byParent)).toList();
    }

    private static VendorUserDto node(Row r, Map<Long, List<Row>> byParent) {
        List<VendorUserDto> children = byParent.getOrDefault(r.vendorUserId(), List.of()).stream()
                .map(c -> node(c, byParent)).toList();
        return new VendorUserDto(r.id(), r.vendorUserId(), r.parentVendorUserId(), r.userName(), r.name(), r.email(),
                r.phone(), r.whiteIp(), r.remark(), r.keyOwner(), r.syncedAt(), children);
    }

    private static VendorUserDto dto(Row r) {
        return new VendorUserDto(r.id(), r.vendorUserId(), r.parentVendorUserId(), r.userName(), r.name(), r.email(),
                r.phone(), r.whiteIp(), r.remark(), r.keyOwner(), r.syncedAt(), List.of());
    }

    private static VendorUserDto unsaved(VendorDtos.VendorUserNode n) {
        return new VendorUserDto(null, n.id(), positive(n.parentId()), n.userName(), n.name(), n.email(), n.phone(),
                null, null, false, null,
                n.children() == null ? List.of() : n.children().stream().map(VendorUserService::unsaved).toList());
    }

    static Set<Long> descendants(List<Row> rows, long rootVendorId) {
        Set<Long> result = new HashSet<>(Set.of(rootVendorId));
        boolean grew = true;
        while (grew) {
            grew = false;
            for (Row r : rows) {
                if (r.parentVendorUserId() != null && result.contains(r.parentVendorUserId()) && result.add(r.vendorUserId())) {
                    grew = true;
                }
            }
        }
        return result;
    }

    /** The vendor reports "no parent" as -1. */
    private static Long positive(Long id) {
        return id == null || id <= 0 ? null : id;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
