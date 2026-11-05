package com.safefare.fleet.notification;

import com.safefare.fleet.common.api.ApiResponse;
import com.safefare.fleet.common.api.PageRequests;
import com.safefare.fleet.notification.NotificationService.NotificationDto;
import com.safefare.fleet.notification.NotificationService.NotificationPoll;
import com.safefare.fleet.security.CurrentUser;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Notifications Center (web and mobile). Any signed-in user; always scoped to the caller's own notifications. */
@RestController
@RequestMapping("/api/v1/notifications")
public class NotificationController {

    private final NotificationService notifications;

    public NotificationController(NotificationService notifications) {
        this.notifications = notifications;
    }

    @GetMapping
    public ApiResponse<List<NotificationDto>> list(
            @RequestParam(defaultValue = "false") boolean unreadOnly,
            @RequestParam(required = false) String type,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_NUMBER) @Min(1) int pageNumber,
            @RequestParam(defaultValue = PageRequests.DEFAULT_PAGE_SIZE) @Min(1) @Max(PageRequests.MAX_PAGE_SIZE) int pageSize) {
        return ApiResponse.page(notifications.list(CurrentUser.get(), unreadOnly, type, pageNumber, pageSize));
    }

    /**
     * Notification panel, for the UI to call every 5 seconds: unread count and newest unread items of the AI Events
     * and Alarm tabs. "See More" is GET /notifications?type=AI_EVENT or ALARM.
     */
    @GetMapping("/poll")
    public ApiResponse<NotificationPoll> poll(@RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit) {
        return ApiResponse.ok(notifications.poll(CurrentUser.get(), limit));
    }

    @GetMapping("/unread-count")
    public ApiResponse<Map<String, Long>> unreadCount() {
        return ApiResponse.ok(Map.of("unread", notifications.unreadCount(CurrentUser.get())));
    }

    @PostMapping("/{id}/read")
    public ApiResponse<NotificationDto> read(@PathVariable long id) {
        return ApiResponse.ok(notifications.setRead(CurrentUser.get(), id, true));
    }

    @PostMapping("/{id}/unread")
    public ApiResponse<NotificationDto> unread(@PathVariable long id) {
        return ApiResponse.ok(notifications.setRead(CurrentUser.get(), id, false));
    }

    /** "Read all" of one tab with {@code type} (AI_EVENT, ALARM); without it, every notification. */
    @PostMapping("/read-all")
    public ApiResponse<Map<String, Integer>> readAll(@RequestParam(required = false) String type) {
        return ApiResponse.ok(Map.of("updated", notifications.markAllRead(CurrentUser.get(), type)));
    }
}
