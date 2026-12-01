package com.nextplease.backend.controller;

import com.nextplease.backend.dto.response.ApiResponse;
import com.nextplease.backend.service.AnalyticsService;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Nhận sự kiện hành vi từ web (xem trang, cuộn, click, tải file, video).
 * Công khai vì khách chưa đăng nhập cũng được đếm; FE gửi bằng sendBeacon nên
 * không mang token. Chặn lạm dụng nhờ RateLimitFilter (theo IP) và giới hạn
 * 50 sự kiện mỗi lô trong {@link AnalyticsService}.
 */
@RestController
@RequestMapping("/api/v1/analytics")
public class AnalyticsController {

    private final AnalyticsService analyticsService;

    public AnalyticsController(AnalyticsService analyticsService) {
        this.analyticsService = analyticsService;
    }

    @PostMapping("/events")
    public ApiResponse<Map<String, Object>> collect(@RequestBody(required = false) String body) {
        return ApiResponse.success(Map.of("saved", analyticsService.ingest(body)));
    }
}
