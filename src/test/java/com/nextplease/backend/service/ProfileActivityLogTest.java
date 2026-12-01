package com.nextplease.backend.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Quy tắc ghi nhật ký hoạt động hồ sơ cho tab Nhật ký của admin. */
class ProfileActivityLogTest {

    @Test
    @DisplayName("Năng lực thêm/bớt: so sánh không phân biệt hoa thường, bỏ trùng và rỗng")
    void addedItems() {
        assertEquals(List.of("Figma"), ProfileService.addedItems(List.of("Canva"), List.of("canva", "Figma", " ", "figma")));
        assertEquals(List.of("Canva"), ProfileService.addedItems(List.of("Figma"), List.of("Figma", "Canva")));
        assertEquals(List.of(), ProfileService.addedItems(List.of("A", "B"), List.of("b", "a")));
        assertEquals(List.of("A"), ProfileService.addedItems(List.of(), List.of("A")));
    }

    @Test
    @DisplayName("Hồ sơ hoàn thiện cần tiêu đề, giới thiệu, trường, ít nhất 1 năng lực và 1 kinh nghiệm")
    void complete() {
        assertTrue(ProfileService.isPortfolioComplete("Designer", "Xin chào", "FPT", 1, 1));
        assertFalse(ProfileService.isPortfolioComplete("Designer", " ", "FPT", 1, 1));
        assertFalse(ProfileService.isPortfolioComplete("Designer", "Xin chào", null, 1, 1));
        assertFalse(ProfileService.isPortfolioComplete("Designer", "Xin chào", "FPT", 0, 1));
        assertFalse(ProfileService.isPortfolioComplete("Designer", "Xin chào", "FPT", 1, 0));
    }
}
