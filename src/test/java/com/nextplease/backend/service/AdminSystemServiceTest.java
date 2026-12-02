package com.nextplease.backend.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.LocalDate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Khoảng ngày cho biểu đồ người dùng mới ở trang admin. */
class AdminSystemServiceTest {

    private static final LocalDate TODAY = LocalDate.parse("2026-12-02");

    private static String range(String from, String to) {
        LocalDate[] r = AdminSystemService.normalizeRange(from, to, TODAY);
        return r[0] + ".." + r[1];
    }

    @Test
    @DisplayName("Mặc định 30 ngày gần nhất; đảo ngược thì đổi chỗ; không vượt quá hôm nay; tối đa 366 ngày")
    void normalizeRange() {
        assertEquals("2026-11-03..2026-12-02", range(null, null));
        assertEquals("2026-10-01..2026-12-02", range("2026-10-01", null));
        assertEquals("2026-10-01..2026-10-31", range("2026-10-31", "2026-10-01"));
        assertEquals("2026-11-01..2026-12-02", range("2026-11-01", "2027-01-15"));
        assertEquals("2025-12-02..2026-12-02", range("2020-01-01", "2026-12-02"));
        assertEquals("2026-11-03..2026-12-02", range("abc", "xyz"));
    }
}
