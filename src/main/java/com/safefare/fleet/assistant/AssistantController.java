package com.safefare.fleet.assistant;

import com.safefare.fleet.assistant.AssistantService.AnswerDto;
import com.safefare.fleet.assistant.AssistantService.Prompt;
import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** AI Fleet Assistant and AI Suggested Prompts (rule-based, simulated). Requires device.read. */
@RestController
@RequestMapping("/api/v1/assistant")
@PreAuthorize("hasAuthority('device.read')")
public class AssistantController {

    public record AskRequest(@NotBlank @Size(max = 500) String question) {
    }

    private final AssistantService assistant;

    public AssistantController(AssistantService assistant) {
        this.assistant = assistant;
    }

    @GetMapping("/prompts")
    public ApiResponse<List<Prompt>> prompts() {
        return ApiResponse.list(AssistantService.PROMPTS);
    }

    @PostMapping("/ask")
    @Transactional(readOnly = true)
    public ApiResponse<AnswerDto> ask(@Valid @RequestBody AskRequest body) {
        return ApiResponse.ok(assistant.ask(CurrentUser.get(), body.question()));
    }
}
