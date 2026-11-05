package com.safefare.fleet.asset;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safefare.fleet.asset.AssetDtos.GroupDto;
import com.safefare.fleet.asset.AssetDtos.GroupRequest;
import com.safefare.fleet.audit.AuditService;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.common.error.ApiException;
import com.safefare.fleet.common.error.ErrorCode;
import com.safefare.fleet.common.persistence.Times;
import com.safefare.fleet.security.AuthPrincipal;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorFirst;
import com.safefare.fleet.vendor.VendorFirst.Local;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.dto.VendorDtos;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Groups (vendor 2.1-2.5). Reads are vendor-first with local fallback; writes go to the vendor first and
 * change local data only after confirmed success.
 */
@Service
public class GroupService {

    public record CreateResult(GroupDto group, boolean syncPending) {
    }

    private static final TypeReference<List<VendorDtos.Group>> GROUPS = new TypeReference<>() { };
    private static final TypeReference<VendorDtos.Group> GROUP = new TypeReference<>() { };
    private static final TypeReference<Object> NONE = new TypeReference<>() { };

    private final VendorClient vendor;
    private final VendorFirst vendorFirst;
    private final AssetSync sync;
    private final DeviceGroupRepository groups;
    private final DeviceRepository devices;
    private final TransactionTemplate tx;
    private final AuditService audit;

    public GroupService(VendorClient vendor, VendorFirst vendorFirst, AssetSync sync, DeviceGroupRepository groups,
                        DeviceRepository devices, TransactionTemplate tx, AuditService audit) {
        this.vendor = vendor;
        this.vendorFirst = vendorFirst;
        this.sync = sync;
        this.groups = groups;
        this.devices = devices;
        this.tx = tx;
        this.audit = audit;
    }

    /** 2.5 GET /group/list (groups of the vendor key owner). */
    public Sourced<List<GroupDto>> list(long tenantId) {
        VendorResult<List<VendorDtos.Group>> result = vendor.get(tenantId, "/group/list", Map.of(), GROUPS);
        return vendorFirst.read(result, List::isEmpty,
                data -> data.stream().filter(g -> g.groupId() != null)
                        .map(g -> GroupDto.of(sync.upsertGroup(tenantId, g)))
                        .sorted(Comparator.comparing(GroupDto::name, String.CASE_INSENSITIVE_ORDER))
                        .toList(),
                data -> data.stream().filter(g -> g.groupId() != null)
                        .map(g -> new GroupDto(null, g.groupId(), g.groupName(), g.email(), g.phone(), null))
                        .toList(),
                () -> {
                    List<GroupDto> local = groups.findAllActive(tenantId).stream().map(GroupDto::of).toList();
                    return Local.of(local, local.isEmpty(), local.stream().map(GroupDto::syncedAt)
                            .filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null));
                });
    }

    /** 2.4 GET /group/one. */
    public Sourced<GroupDto> get(long tenantId, long id) {
        DeviceGroup local = load(tenantId, id);
        VendorResult<VendorDtos.Group> result = local.getVendorGroupId() == null ? VendorResult.notLinked()
                : vendor.get(tenantId, "/group/one", Map.of("groupId", local.getVendorGroupId()), GROUP);
        return vendorFirst.read(result, g -> g.groupId() == null,
                g -> GroupDto.of(sync.upsertGroup(tenantId, g)),
                g -> new GroupDto(id, g.groupId(), g.groupName(), g.email(), g.phone(), null),
                () -> Local.of(GroupDto.of(local), false, local.getSyncedAt()));
    }

    /**
     * 2.1 POST /group/add. The vendor returns no id (data: null), so the new group is located with 2.5 by
     * exact name among groups not yet known locally. If that is ambiguous, nothing is stored locally and
     * the result is marked syncPending; the next list call imports it (no duplicate is created).
     */
    public CreateResult create(AuthPrincipal actor, GroupRequest req) {
        VendorFirst.requireWriteSuccess(vendor.post(actor.tenantId(), "/group/add",
                new VendorDtos.GroupWrite(null, req.name().trim(), blankToNull(req.email()), blankToNull(req.phone()), null),
                NONE));
        VendorResult<List<VendorDtos.Group>> listed = vendor.get(actor.tenantId(), "/group/list", Map.of(), GROUPS);
        Optional<VendorDtos.Group> created = Optional.empty();
        if (listed.isSuccess() && listed.data() != null) {
            List<VendorDtos.Group> candidates = listed.data().stream()
                    .filter(g -> g.groupId() != null && req.name().trim().equals(g.groupName()))
                    .filter(g -> groups.findByTenantIdAndVendorGroupId(actor.tenantId(), g.groupId()).isEmpty())
                    .toList();
            if (candidates.size() == 1) {
                created = Optional.of(candidates.get(0));
            }
        }
        if (created.isEmpty()) {
            audit(actor, "GROUP_CREATE", null, req);
            return new CreateResult(null, true);
        }
        VendorDtos.Group g = created.get();
        GroupDto dto = tx.execute(s -> {
            DeviceGroup group = sync.upsertGroup(actor.tenantId(), g);
            // Owner is a tenant member (FK on tenant_id, owner_user_id). The Safe-Fare Admin has no tenant, so a
            // group it creates has no owner; who created it is in audit_log (GROUP_CREATE, actor_user_id).
            if (!actor.isPlatform()) {
                group.setOwnerUserId(actor.userId());
            }
            audit(actor, "GROUP_CREATE", group.getId(), req);
            return GroupDto.of(group);
        });
        return new CreateResult(dto, false);
    }

    /** 2.2 POST /group/modify. */
    public GroupDto update(AuthPrincipal actor, long id, GroupRequest req) {
        DeviceGroup local = load(actor.tenantId(), id);
        Long vendorId = requireLinked(local.getVendorGroupId());
        VendorFirst.requireWriteSuccess(vendor.post(actor.tenantId(), "/group/modify",
                new VendorDtos.GroupWrite(vendorId, req.name().trim(), blankToNull(req.email()), blankToNull(req.phone()), null),
                NONE));
        return tx.execute(s -> {
            DeviceGroup group = load(actor.tenantId(), id);
            group.setName(req.name().trim());
            group.setEmail(blankToNull(req.email()));
            group.setPhone(blankToNull(req.phone()));
            group.setSyncedAt(Times.now());
            audit(actor, "GROUP_UPDATE", id, req);
            return GroupDto.of(groups.save(group));
        });
    }

    /**
     * 2.3 GET /group/remove. The vendor also deletes every device in the group, so a group that still has
     * devices requires {@code cascadeDevices=true}. Local rows are soft-deleted after confirmed success.
     */
    public void delete(AuthPrincipal actor, long id, boolean cascadeDevices) {
        DeviceGroup local = load(actor.tenantId(), id);
        Long vendorId = requireLinked(local.getVendorGroupId());
        if (!cascadeDevices && devices.countActiveInGroup(actor.tenantId(), id) > 0) {
            throw new ApiException(ErrorCode.GROUP_HAS_DEVICES);
        }
        VendorFirst.requireWriteSuccess(vendor.get(actor.tenantId(), "/group/remove", Map.of("ids", vendorId), NONE));
        tx.executeWithoutResult(s -> {
            Instant now = Times.now();
            DeviceGroup group = load(actor.tenantId(), id);
            int removed = devices.softDeleteInGroup(actor.tenantId(), id, now);
            group.setDeletedAt(now);
            groups.save(group);
            audit.record(actor.tenantId(), actor.userId(), "GROUP_DELETE", "DEVICE_GROUP", id,
                    Map.of("vendorGroupId", vendorId), Map.of("devicesDeleted", removed));
        });
    }

    DeviceGroup load(long tenantId, long id) {
        return groups.findActive(tenantId, id).orElseThrow(() -> ApiException.notFound("Group"));
    }

    private void audit(AuthPrincipal actor, String action, Long id, GroupRequest req) {
        audit.record(actor.tenantId(), actor.userId(), action, "DEVICE_GROUP", id, null, req);
    }

    static Long requireLinked(Long vendorId) {
        if (vendorId == null) {
            throw new ApiException(ErrorCode.OPERATION_NOT_ALLOWED, "This record is not linked to the vendor; no change was made");
        }
        return vendorId;
    }

    static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
