package com.safefare.fleet.voice;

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
import com.safefare.fleet.vendor.VendorTimes;
import com.safefare.fleet.vendor.dto.VendorDtos;
import com.safefare.fleet.vendoruser.VendorUserService;
import com.safefare.fleet.voice.VoiceRepository.Row;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Custom voices: 9.1 upload (WAV), 9.2 voices of a vendor user, 10.6 voices usable for fence broadcasts.
 * Voices are used by the CUSTOM_VOICE instruction (8.14, by URL) and fence broadcasts (by vendor id).
 */
@Service
public class VoiceService {

    public record VoiceDto(Long id, Long vendorVoiceId, String name, BigDecimal fileSizeMb, String path, String url,
                           Long vendorUserId, Short importType, Instant createdAt, Instant syncedAt) {
    }

    /** The vendor accepts WAV only (9.1). */
    static final long MAX_BYTES = 10L * 1024 * 1024;

    private static final TypeReference<List<VendorDtos.Voice>> VOICES = new TypeReference<>() { };
    private static final TypeReference<Object> NONE = new TypeReference<>() { };

    private final VendorClient vendor;
    private final VendorFirst vendorFirst;
    private final VoiceRepository voices;
    private final VendorUserService vendorUsers;
    private final VendorTimes times;
    private final AuditService audit;

    public VoiceService(VendorClient vendor, VendorFirst vendorFirst, VoiceRepository voices,
                        VendorUserService vendorUsers, VendorTimes times, AuditService audit) {
        this.vendor = vendor;
        this.vendorFirst = vendorFirst;
        this.voices = voices;
        this.vendorUsers = vendorUsers;
        this.times = times;
        this.audit = audit;
    }

    /** 9.2 GET /voice/getVoice for a vendor user (local vendor-user id; default the key owner). */
    public Sourced<List<VoiceDto>> list(long tenantId, Long vendorUserLocalId) {
        long vendorUserId = vendorUsers.vendorUserId(tenantId, vendorUserLocalId);
        VendorResult<List<VendorDtos.Voice>> result = vendor.get(tenantId, "/voice/getVoice",
                Map.of("userId", vendorUserId), VOICES);
        return read(tenantId, result, vendorUserId, true);
    }

    /** 10.6 GET /path/getVoice: voices of the key owner selectable for fence broadcasts. */
    public Sourced<List<VoiceDto>> fenceVoices(long tenantId) {
        VendorResult<List<VendorDtos.Voice>> result = vendor.get(tenantId, "/path/getVoice", Map.of(), VOICES);
        return read(tenantId, result, null, false);
    }

    private Sourced<List<VoiceDto>> read(long tenantId, VendorResult<List<VendorDtos.Voice>> result, Long vendorUserId,
                                         boolean complete) {
        return vendorFirst.read(result, List::isEmpty,
                data -> {
                    Set<Long> seen = new HashSet<>();
                    for (VendorDtos.Voice v : data) {
                        if (v.id() != null) {
                            seen.add(v.id());
                            voices.upsert(tenantId, v.id(), v.name(), size(v.fileSize()), v.path(), v.ftpPath(),
                                    v.userId() == null ? vendorUserId : v.userId(), v.importType(), times.parse(v.createTime()));
                        }
                    }
                    if (complete && vendorUserId != null) {
                        voices.softDeleteMissing(tenantId, vendorUserId, seen);
                    }
                    return seen.stream().map(id -> voices.findByVendorId(tenantId, id).orElseThrow())
                            .sorted(Comparator.comparing(Row::name, String.CASE_INSENSITIVE_ORDER)).map(VoiceService::dto).toList();
                },
                data -> data.stream().map(v -> new VoiceDto(null, v.id(), v.name(), size(v.fileSize()), v.path(),
                        url(v.ftpPath(), v.path()), v.userId(), v.importType() == null ? null : v.importType().shortValue(),
                        times.parse(v.createTime()), null)).toList(),
                () -> {
                    List<VoiceDto> local = voices.findActive(tenantId, vendorUserId).stream().map(VoiceService::dto).toList();
                    return Local.of(local, local.isEmpty(), null);
                });
    }

    /** 9.1 POST /voice/addVoice (multipart: userId, name, file); the vendor returns no id, so 9.2 is re-read. */
    public List<VoiceDto> upload(AuthPrincipal actor, String name, MultipartFile file, Long vendorUserLocalId) {
        long tenantId = actor.tenantId();
        if (name == null || name.isBlank() || name.length() > 120) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "name is required (at most 120 characters)");
        }
        String filename = file == null ? null : file.getOriginalFilename();
        if (file == null || file.isEmpty() || filename == null || !filename.toLowerCase().endsWith(".wav")) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "A non-empty .wav file is required");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new ApiException(ErrorCode.INVALID_VALUE, "The file may not exceed 10 MB");
        }
        long vendorUserId = vendorUsers.vendorUserId(tenantId, vendorUserLocalId);
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new ApiException(ErrorCode.MALFORMED_REQUEST, "The file could not be read");
        }
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("userId", String.valueOf(vendorUserId));
        form.add("name", name.trim());
        form.add("file", new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return filename;
            }
        });
        VendorFirst.requireWriteSuccess(vendor.postForm(tenantId, "/voice/addVoice", form, NONE));
        audit.record(tenantId, actor.userId(), "VOICE_UPLOAD", "CUSTOM_VOICE", null, null,
                Map.of("name", name.trim(), "vendorUserId", vendorUserId, "bytes", bytes.length));
        return list(tenantId, vendorUserLocalId).data();
    }

    /** Vendor voice id for a local voice id (fence broadcasts reference vendor ids). */
    public long vendorVoiceId(long tenantId, long localId) {
        Row row = voices.findActive(tenantId, localId).orElseThrow(() -> ApiException.notFound("Voice"));
        if (row.vendorVoiceId() == null) {
            throw new ApiException(ErrorCode.INVALID_REFERENCE, "The voice is not linked to the vendor");
        }
        return row.vendorVoiceId();
    }

    /** Local voice id for a vendor voice id, if stored. */
    public Long localVoiceId(long tenantId, Long vendorVoiceId) {
        return vendorVoiceId == null ? null : voices.findByVendorId(tenantId, vendorVoiceId).map(Row::id).orElse(null);
    }

    private static VoiceDto dto(Row r) {
        return new VoiceDto(r.id(), r.vendorVoiceId(), r.name(), r.fileSizeMb(), r.vendorPath(),
                url(r.ftpBaseUrl(), r.vendorPath()), r.vendorUserId(), r.importType(), r.vendorCreatedAt(), r.syncedAt());
    }

    /** The playable address is ftpPath + path (10.6). */
    static String url(String base, String path) {
        if (base == null || path == null) {
            return null;
        }
        return base.endsWith("/") && path.startsWith("/") ? base + path.substring(1)
                : !base.endsWith("/") && !path.startsWith("/") ? base + "/" + path : base + path;
    }

    private static BigDecimal size(Double mb) {
        return mb == null || mb < 0 || mb >= 1_000_000 ? null : BigDecimal.valueOf(mb).setScale(2, RoundingMode.HALF_UP);
    }
}
