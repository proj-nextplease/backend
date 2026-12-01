package com.nextplease.backend.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextplease.backend.exception.AppException;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;

/** Ghi nhận sự kiện cho tab GA4 của admin. */
class AnalyticsServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    private final AnalyticsService service = new AnalyticsService(jdbc, mapper);

    private Map<String, Object> clean(String json) throws Exception {
        return AnalyticsService.sanitize(mapper.readTree(json));
    }

    @Test
    @DisplayName("Đường dẫn: bỏ query, gộp id, bỏ trang admin")
    void normalizePath() {
        assertEquals("/jobs/:id", AnalyticsService.normalizePath("/jobs/3f2b8c1e-1a2b-4c3d-8e9f-0a1b2c3d4e5f?ref=x"));
        assertEquals("/companies/:id/jobs", AnalyticsService.normalizePath("/companies/42/jobs/"));
        assertEquals("/p/ten-ban", AnalyticsService.normalizePath("/p/ten-ban#top"));
        assertEquals("/", AnalyticsService.normalizePath("/"));
        assertNull(AnalyticsService.normalizePath("/nextplease-admin-portal/b2b-reviews/finance"));
        assertNull(AnalyticsService.normalizePath("https://evil.example/x"));
    }

    @Test
    @DisplayName("Sự kiện: chỉ nhận tên trong danh sách, mốc cuộn hợp lệ, thời gian tương tác có trần")
    void sanitize() throws Exception {
        assertNull(clean("{\"name\":\"purchase\",\"path\":\"/\"}"));
        assertNull(clean("{\"name\":\"scroll\",\"path\":\"/\",\"value\":60}"));
        assertEquals(75, clean("{\"name\":\"scroll\",\"path\":\"/\",\"value\":75}").get("value"));
        assertNull(clean("{\"name\":\"user_engagement\",\"path\":\"/\",\"value\":0}"));
        assertEquals(AnalyticsService.MAX_ENGAGEMENT_MS,
                clean("{\"name\":\"user_engagement\",\"path\":\"/\",\"value\":999999999}").get("value"));
        Map<String, Object> click = clean("{\"name\":\"click\",\"path\":\"/jobs\",\"label\":\"  Đăng   ký \"}");
        assertEquals("Đăng ký", click.get("label"));
    }

    @Test
    @DisplayName("Lô thiếu mã phiên bị từ chối; lô chỉ có sự kiện rác không ghi gì")
    void ingest() {
        assertThrows(AppException.class, () -> service.ingest("{\"clientId\":\"x\",\"sessionId\":\"y\",\"events\":[]}"));
        assertThrows(AppException.class, () -> service.ingest("khong-phai-json"));
        int saved = service.ingest("{\"clientId\":\"abcd1234\",\"sessionId\":\"efgh5678\",\"events\":[{\"name\":\"nope\",\"path\":\"/\"}]}");
        assertEquals(0, saved);
        verify(jdbc, never()).batchUpdate(anyString(), any(SqlParameterSource[].class));
        assertEquals(1, service.ingest("{\"clientId\":\"abcd1234\",\"sessionId\":\"efgh5678\",\"events\":[{\"name\":\"page_view\",\"path\":\"/jobs\"}]}"));
    }
}
