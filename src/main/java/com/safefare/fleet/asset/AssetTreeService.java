package com.safefare.fleet.asset;

import com.fasterxml.jackson.core.type.TypeReference;
import com.safefare.fleet.asset.AssetDtos.DeviceDto;
import com.safefare.fleet.asset.AssetDtos.GroupDto;
import com.safefare.fleet.common.api.Sourced;
import com.safefare.fleet.vendor.VendorClient;
import com.safefare.fleet.vendor.VendorFirst;
import com.safefare.fleet.vendor.VendorFirst.Local;
import com.safefare.fleet.vendor.VendorResult;
import com.safefare.fleet.vendor.dto.VendorDtos;
import com.safefare.fleet.vendoruser.VendorUserService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Asset tree (vendor 2.6 GET /monitor/getUserDevice): the groups of a vendor user, each with its devices, plus
 * per-group and overall counts for the home dashboard (totals, expired, model distribution).
 */
@Service
public class AssetTreeService {

    public record GroupNode(GroupDto group, int deviceCount, int expiredCount, List<DeviceDto> devices) {
    }

    public record TreeDto(int groupCount, int deviceCount, int expiredCount, Map<String, Integer> byModelId,
                          List<GroupNode> groups) {
    }

    private static final TypeReference<List<VendorDtos.GroupWithVehicles>> TREE = new TypeReference<>() { };

    private final VendorClient vendor;
    private final VendorFirst vendorFirst;
    private final AssetSync sync;
    private final DeviceGroupRepository groups;
    private final DeviceRepository devices;
    private final VendorUserService vendorUsers;

    public AssetTreeService(VendorClient vendor, VendorFirst vendorFirst, AssetSync sync, DeviceGroupRepository groups,
                            DeviceRepository devices, VendorUserService vendorUsers) {
        this.vendor = vendor;
        this.vendorFirst = vendorFirst;
        this.sync = sync;
        this.groups = groups;
        this.devices = devices;
        this.vendorUsers = vendorUsers;
    }

    /** @param vendorUserLocalId local vendor-user id (GET /vendor-users); default the API key owner */
    public Sourced<TreeDto> tree(long tenantId, Long vendorUserLocalId) {
        Map<String, Object> query = vendorUserLocalId == null ? Map.of()
                : Map.of("userId", vendorUsers.vendorUserId(tenantId, vendorUserLocalId));
        VendorResult<List<VendorDtos.GroupWithVehicles>> result = vendor.get(tenantId, "/monitor/getUserDevice", query, TREE);
        return vendorFirst.read(result, List::isEmpty,
                data -> {
                    List<GroupNode> nodes = new ArrayList<>();
                    for (VendorDtos.GroupWithVehicles g : data) {
                        if (g.groupId() == null) {
                            continue;
                        }
                        DeviceGroup group = sync.upsertGroup(tenantId, g.groupId(), g.groupName(), g.email(), g.phone());
                        List<VendorDtos.Vehicle> vehicles = g.vehicleList() == null ? List.of() : g.vehicleList();
                        nodes.add(node(GroupDto.of(group), sync.upsertVehicles(tenantId, vehicles).stream().map(DeviceDto::of).toList()));
                    }
                    return tree(nodes);
                },
                data -> tree(data.stream().filter(g -> g.groupId() != null)
                        .map(g -> node(new GroupDto(null, g.groupId(), g.groupName(), g.email(), g.phone(), null),
                                (g.vehicleList() == null ? List.<VendorDtos.Vehicle>of() : g.vehicleList()).stream()
                                        .map(DeviceService::unsaved).toList()))
                        .toList()),
                () -> {
                    if (vendorUserLocalId != null) {
                        // Local rows do not record the owning vendor user, so a per-user tree cannot be served locally.
                        return Local.of(tree(List.of()), true, null);
                    }
                    Map<Long, List<DeviceDto>> byGroup = new LinkedHashMap<>();
                    for (Device d : devices.findAllActive(tenantId)) {
                        byGroup.computeIfAbsent(d.getGroupId(), k -> new ArrayList<>()).add(DeviceDto.of(d));
                    }
                    List<GroupNode> nodes = groups.findAllActive(tenantId).stream()
                            .map(g -> node(GroupDto.of(g), byGroup.getOrDefault(g.getId(), List.of()))).toList();
                    Instant synced = devices.lastSyncedAt(tenantId);
                    return Local.of(tree(nodes), nodes.isEmpty(), synced);
                });
    }

    private static GroupNode node(GroupDto group, List<DeviceDto> list) {
        Instant now = Instant.now();
        List<DeviceDto> sorted = list.stream()
                .sorted(Comparator.comparing(DeviceDto::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))).toList();
        int expired = (int) sorted.stream().filter(d -> d.expiresAt() != null && d.expiresAt().isBefore(now)).count();
        return new GroupNode(group, sorted.size(), expired, sorted);
    }

    private static TreeDto tree(List<GroupNode> nodes) {
        Map<String, Integer> byModel = new LinkedHashMap<>();
        nodes.stream().flatMap(n -> n.devices().stream())
                .map(d -> d.modelId() == null ? "UNKNOWN" : String.valueOf(d.modelId()))
                .forEach(m -> byModel.merge(m, 1, Integer::sum));
        List<GroupNode> sorted = nodes.stream()
                .sorted(Comparator.comparing((GroupNode n) -> n.group().name(), Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .toList();
        return new TreeDto(sorted.size(), sorted.stream().mapToInt(GroupNode::deviceCount).sum(),
                sorted.stream().mapToInt(GroupNode::expiredCount).sum(), byModel, sorted);
    }
}
