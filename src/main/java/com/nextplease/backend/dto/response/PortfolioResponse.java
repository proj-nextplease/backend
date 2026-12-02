package com.nextplease.backend.dto.response;

import com.nextplease.backend.dto.CredentialDto;
import com.nextplease.backend.dto.ExperienceDto;
import com.nextplease.backend.dto.SkillItemDto;
import java.util.List;
import java.util.Map;

public record PortfolioResponse(
        String name,
        String headline,
        String school,
        String location,
        String bio,
        List<String> skills,
        List<SkillItemDto> skillDetails,
        Map<String, Object> avatar,
        String avatarUrl,
        String publicSlug,
        String coverBannerUrl,
        String coverBannerPos,
        List<ExperienceDto> experiences,
        List<CredentialDto> credentials,
        boolean onboardingCompleted,
        int reputationScore,
        long totalExp,
        int currentLevel,
        long npBalance,
        String selectedTheme,
        boolean themeUnlocked,
        boolean openToWork,
        Map<String, Object> socialLinks,
        /** Phiên bản văn bản pháp lý mà người dùng đã đồng ý; null nếu chưa bao giờ. */
        String legalConsentVersion,
        boolean isExported,
        int exportCount,
        /** Đã sửa hồ sơ sau lần "Cập nhật website" gần nhất: website công khai đang là bản cũ. */
        boolean hasUnpublishedChanges
) {
}
