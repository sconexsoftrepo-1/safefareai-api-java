package com.safefare.fleet.voice;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.security.CurrentUser;
import com.safefare.fleet.voice.VoiceService.VoiceDto;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/** Custom voices (vendor 9.1, 9.2, 10.6). vendorUserId parameters are local vendor-user ids. */
@RestController
@RequestMapping("/api/v1/voices")
public class VoiceController {

    private final VoiceService voices;

    public VoiceController(VoiceService voices) {
        this.voices = voices;
    }

    /** 9.2 voices of a vendor user (default: the API key owner). */
    @GetMapping
    @PreAuthorize("hasAuthority('voice.read')")
    public ApiResponse<List<VoiceDto>> list(@RequestParam(required = false) Long vendorUserId) {
        return ApiResponse.sourced(voices.list(CurrentUser.tenantId(), vendorUserId));
    }

    /** 10.6 voices selectable as a fence broadcast (voiceId in geofence broadcasts). */
    @GetMapping("/fence")
    @PreAuthorize("hasAuthority('geofence.read')")
    public ApiResponse<List<VoiceDto>> fenceVoices() {
        return ApiResponse.sourced(voices.fenceVoices(CurrentUser.tenantId()));
    }

    /** 9.1 upload a WAV file (multipart fields: name, file, optional vendorUserId). Returns the refreshed list. */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('voice.create')")
    public ResponseEntity<ApiResponse<List<VoiceDto>>> upload(@RequestParam String name,
                                                              @RequestPart MultipartFile file,
                                                              @RequestParam(required = false) Long vendorUserId) {
        return ResponseEntity.status(201).body(ApiResponse.created(
                voices.upload(CurrentUser.get(), name, file, vendorUserId)));
    }
}
