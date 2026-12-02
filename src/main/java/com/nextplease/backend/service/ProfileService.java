package com.nextplease.backend.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextplease.backend.dto.CredentialDto;
import com.nextplease.backend.dto.ExperienceDto;
import com.nextplease.backend.dto.SkillItemDto;
import com.nextplease.backend.dto.request.PortfolioRequest;
import com.nextplease.backend.dto.response.PortfolioResponse;
import com.nextplease.backend.dto.response.PublicPortfolioResponse;
import com.nextplease.backend.util.ExperienceDates;
import com.nextplease.backend.exception.AppException;
import com.nextplease.backend.util.Slugs;
import com.nextplease.backend.exception.ResourceNotFoundException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProfileService {

    private static final Logger log = LoggerFactory.getLogger(ProfileService.class);

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final ReputationService reputationService;
    private final ConfigService configService;
    private final UserJitProvisioningService userJitProvisioningService;
    private final CurrentUserService currentUserService;
    private final LegalConsentService legalConsentService;
    private final AiVerificationWorker aiVerificationWorker;
    private final boolean jwtEnabled;

    private final AmbassadorService ambassadorService;

    public ProfileService(
            NamedParameterJdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            ReputationService reputationService,
            ConfigService configService,
            UserJitProvisioningService userJitProvisioningService,
            CurrentUserService currentUserService,
            LegalConsentService legalConsentService,
            AmbassadorService ambassadorService,
            @org.springframework.beans.factory.annotation.Autowired(required = false) AiVerificationWorker aiVerificationWorker,
            @Value("${app.security.jwt.enabled:false}") boolean jwtEnabled) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.reputationService = reputationService;
        this.configService = configService;
        this.userJitProvisioningService = userJitProvisioningService;
        this.currentUserService = currentUserService;
        this.legalConsentService = legalConsentService;
        this.ambassadorService = ambassadorService;
        this.aiVerificationWorker = aiVerificationWorker;
        this.jwtEnabled = jwtEnabled;
    }

    private HttpServletRequest getCurrentRequest() {
        org.springframework.web.context.request.RequestAttributes attrs = org.springframework.web.context.request.RequestContextHolder
                .getRequestAttributes();
        if (attrs instanceof org.springframework.web.context.request.ServletRequestAttributes servletAttrs) {
            return servletAttrs.getRequest();
        }
        return null;
    }

    private UUID getCurrentUserSupabaseId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken jwtAuthenticationToken) {
            return UUID.fromString(jwtAuthenticationToken.getToken().getSubject());
        }

        if (jwtEnabled) {
            throw new ResourceNotFoundException("Yêu cầu phiên đăng nhập Supabase đã xác thực.");
        }

        // Fallback for dev mode where APP_SECURITY_JWT_ENABLED = false
        HttpServletRequest request = getCurrentRequest();
        if (request != null) {
            String authHeader = request.getHeader("Authorization");
            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                String token = authHeader.substring(7);
                try {
                    String[] parts = token.split("\\.");
                    if (parts.length >= 2) {
                        String payloadJson = new String(Base64.getUrlDecoder().decode(parts[1]));
                        Map<?, ?> claims = objectMapper.readValue(payloadJson, Map.class);
                        Object sub = claims.get("sub");
                        if (sub instanceof String subStr) {
                            return UUID.fromString(subStr);
                        }
                    }
                } catch (Exception e) {
                    log.warn("Failed to parse JWT token manually from header: {}", e.getMessage());
                }
            }
        }

        throw new ResourceNotFoundException("Yêu cầu phiên đăng nhập Supabase đã xác thực.");
    }

    public Map<String, Object> getPublicProfile(UUID userId) {
        try {
            Map<String, Object> row = jdbcTemplate.queryForMap("""
                    select u.display_name as name, u.email,
                           p.headline, p.major, p.avatar_url,
                           p.reputation_score, p.current_level, p.total_exp,
                           p.credentials::text as credentials, p.bio,
                           s.name as school
                    from app_users u
                    join profiles p on p.user_id = u.id
                    left join schools s on s.id = p.school_id
                    where u.id = :userId
                    """, Map.of("userId", userId));
            return row;
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            throw new com.nextplease.backend.exception.ResourceNotFoundException("Không tìm thấy hồ sơ ứng viên.");
        }
    }

    @Transactional
    public PortfolioResponse getPortfolio() {
        UUID supabaseUserId = getCurrentUserSupabaseId();

        // 1. Get user details from app_users and wallet
        Map<String, Object> user;
        try {
            user = jdbcTemplate.queryForMap("""
                    select u.id, u.display_name, u.email, coalesce(w.np_balance, 0) as np_balance
                    from app_users u
                    left join wallets w on w.user_id = u.id
                    where u.supabase_user_id = :supabaseUserId
                    """, Map.of("supabaseUserId", supabaseUserId));
        } catch (EmptyResultDataAccessException e) {
            // User does not exist locally -> JIT Provisioning (OAuth flow fallback)
            Map<String, Object> claims = getJwtClaims();
            Object emailObj = claims.get("email");
            String email = emailObj instanceof String ? (String) emailObj : "";
            if (email.isBlank()) {
                throw new ResourceNotFoundException("Tài khoản người dùng chưa được khởi tạo.");
            }

            String displayName = "";
            Object userMetadata = claims.get("user_metadata");
            if (userMetadata instanceof Map<?, ?> metadataMap) {
                Object fullName = metadataMap.get("full_name");
                if (fullName instanceof String fullNameStr) {
                    displayName = fullNameStr;
                }
            }
            if (displayName.isBlank()) {
                Object nameObj = claims.get("name");
                if (nameObj instanceof String nameStr) {
                    displayName = nameStr;
                }
            }
            if (displayName.isBlank()) {
                displayName = email.split("@")[0];
            }

            String provider = "supabase";
            Object appMetadata = claims.get("app_metadata");
            if (appMetadata instanceof Map<?, ?> appMetadataMap) {
                Object providerObj = appMetadataMap.get("provider");
                if (providerObj instanceof String providerStr && !providerStr.isBlank()) {
                    provider = providerStr;
                }
            }

            try {
                com.nextplease.backend.entity.AppUser provisioned = userJitProvisioningService.provisionLocalUserJit(
                        supabaseUserId, email, displayName, provider, currentUserService.avatarUrlFromToken());
                user = Map.of(
                        "id", provisioned.getId(),
                        "display_name", provisioned.getDisplayName(),
                        "email", provisioned.getEmail(),
                        "np_balance", 0L);
            } catch (org.springframework.dao.DataIntegrityViolationException dive) {
                /*
                 * app_users có HAI ràng buộc duy nhất: supabase_user_id và email.
                 * Khối này trước đây mặc định vi phạm luôn là supabase_user_id
                 * ("ai đó vừa tạo song song") rồi truy lại theo đúng cột đó.
                 * Khi thứ bị vi phạm là EMAIL thì truy vấn ra 0 dòng và ném
                 * EmptyResultDataAccessException — người dùng nhận 503
                 * "Database is temporarily unavailable", một thông báo vừa sai
                 * vừa không chỉ ra được việc cần làm.
                 */
                List<Map<String, Object>> existing = jdbcTemplate.queryForList("""
                        select u.id, u.display_name, u.email, u.supabase_user_id,
                               coalesce(w.np_balance, 0) as np_balance
                        from app_users u
                        left join wallets w on w.user_id = u.id
                        where u.supabase_user_id = :supabaseUserId
                        """, Map.of("supabaseUserId", supabaseUserId));

                if (!existing.isEmpty()) {
                    log.info("Concurrent JIT provisioning detected for {}. Reusing existing row.", supabaseUserId);
                    user = existing.get(0);
                } else {
                    /*
                     * Không phải tạo song song. Đụng email: đã có tài khoản khác
                     * mang đúng email này. Xảy ra khi người dùng bị xoá khỏi
                     * Supabase Auth rồi đăng nhập lại (sinh supabase_user_id
                     * mới) trong khi dòng app_users cũ vẫn còn.
                     * Nói thẳng ra thay vì để nó thành 503 khó hiểu.
                     */
                    List<Map<String, Object>> byEmail = jdbcTemplate.queryForList(
                            "select id, supabase_user_id from app_users where lower(btrim(email)) = lower(btrim(:email))",
                            Map.of("email", email == null ? "" : email));

                    if (!byEmail.isEmpty()) {
                        throw new com.nextplease.backend.exception.AppException(
                                org.springframework.http.HttpStatus.CONFLICT,
                                "Email " + email + " đã gắn với một tài khoản khác (app_users.id="
                                        + byEmail.get(0).get("id") + ", supabase_user_id="
                                        + byEmail.get(0).get("supabase_user_id")
                                        + "). Tài khoản Supabase hiện tại là " + supabaseUserId
                                        + ". Xoá dòng app_users cũ, hoặc trỏ supabase_user_id của nó sang giá trị mới.");
                    }
                    throw dive;
                }
            }
        }

        UUID userId = (UUID) user.get("id");
        String displayName = (String) user.get("display_name");

        // 2. Get profile details. If not exist, dynamically create one
        Map<String, Object> profile;
        try {
            profile = jdbcTemplate.queryForMap(
                    """
                            select id, headline, bio, location, school_id, avatar_config, avatar_url, public_slug, cover_banner_url, cover_banner_pos, credentials, onboarding_completed, reputation_score, total_exp, current_level, selected_theme, theme_unlocked, open_to_work, social_links, export_count, last_exported_at, content_updated_at
                            from profiles where user_id = :userId
                            """,
                    Map.of("userId", userId));
        } catch (EmptyResultDataAccessException e) {
            log.info("Profile not found for user {}, creating default profile", userId);
            UUID profileId = UUID.randomUUID();
            jdbcTemplate.update("""
                    insert into profiles (id, user_id, headline, visibility)
                    values (:id, :userId, 'Ứng viên Fonlio', '{}'::jsonb)
                    """, Map.of("id", profileId, "userId", userId));

            profile = jdbcTemplate.queryForMap(
                    """
                            select id, headline, bio, location, school_id, avatar_config, avatar_url, public_slug, cover_banner_url, cover_banner_pos, credentials, onboarding_completed, reputation_score, total_exp, current_level, selected_theme, theme_unlocked, open_to_work, social_links, export_count, last_exported_at, content_updated_at
                            from profiles where user_id = :userId
                            """,
                    Map.of("userId", userId));
        }

        UUID profileId = (UUID) profile.get("id");
        String headline = (String) profile.get("headline");
        String bio = (String) profile.get("bio");
        String location = (String) profile.get("location");
        UUID schoolId = (UUID) profile.get("school_id");

        // 3. Get school name
        String schoolName = "";
        if (schoolId != null) {
            try {
                schoolName = jdbcTemplate.queryForObject("""
                        select name from schools where id = :schoolId
                        """, Map.of("schoolId", schoolId), String.class);
            } catch (EmptyResultDataAccessException ignored) {
            }
        }

        // 4. Parse JSON columns
        Map<String, Object> avatarConfig = parseJsonMap(getJsonString(profile.get("avatar_config")));
        String avatarUrl = syncSocialAvatar(userId, (String) profile.get("avatar_url"));
        String publicSlug = ensurePublicSlug(userId, (String) profile.get("public_slug"), displayName);
        String coverBannerUrl = (String) profile.get("cover_banner_url");
        String coverBannerPos = (String) profile.get("cover_banner_pos");
        List<CredentialDto> credentials = parseCredentialsJson(getJsonString(profile.get("credentials")));

        // 5. Get skills
        List<String> skills = jdbcTemplate.query("""
                select s.name from skills s
                join profile_skills ps on ps.skill_id = s.id
                where ps.profile_id = :profileId
                """, Map.of("profileId", profileId), (rs, rowNum) -> rs.getString("name"));

        List<SkillItemDto> skillDetails = jdbcTemplate.query(
                """
                        select s.name, coalesce(s.category, 'TECH') as category, coalesce(ps.proficiency_level, 'INTERMEDIATE') as proficiency_level
                        from skills s
                        join profile_skills ps on ps.skill_id = s.id
                        where ps.profile_id = :profileId
                        order by ps.created_at asc
                        """,
                Map.of("profileId", profileId), (rs, rowNum) -> new SkillItemDto(
                        rs.getString("name"),
                        rs.getString("category"),
                        rs.getString("proficiency_level")));

        // 6. Get experiences: Portfolio chỉ hiển thị và quản lý các dự án ĐÃ ĐƯỢC DUYỆT (APPROVED).
        // Các minh chứng đang chờ duyệt (PENDING) hoặc từ chối (REJECTED) được quản lý riêng tại trang Minh chứng (Credentials).
        List<ExperienceDto> experiences = jdbcTemplate.query(
                """
                        select id, project_name, position, description, started_at, ended_at, started_at_has_day, ended_at_has_day,
                               proof_images::text as proof_images,
                               category, role_level, proof_link, verification_status from experiences
                        where profile_id = :profileId
                          and verification_status = 'APPROVED'
                        order by created_at asc
                        """,
                Map.of("profileId", profileId), (rs, rowNum) -> new ExperienceDto(
                        rs.getString("id"),
                        rs.getString("position"),
                        rs.getString("project_name"),
                        rs.getString("description"),
                        ExperienceDates.format(rs.getDate("started_at"), rs.getBoolean("started_at_has_day")),
                        ExperienceDates.format(rs.getDate("ended_at"), rs.getBoolean("ended_at_has_day")),
                        deserializeImages(rs.getString("proof_images")),
                        rs.getString("category"),
                        rs.getString("role_level"),
                        rs.getString("proof_link"),
                        true,
                        ExperienceRewards.expFor(rs.getString("category")),
                        ExperienceRewards.rsFor(rs.getString("role_level")),
                        rs.getString("verification_status")));

        boolean onboardingCompleted = profile.get("onboarding_completed") != null
                && (Boolean) profile.get("onboarding_completed");
        int reputationScore = profile.get("reputation_score") != null
                ? ((Number) profile.get("reputation_score")).intValue()
                : 0;
        long totalExp = profile.get("total_exp") != null ? ((Number) profile.get("total_exp")).longValue() : 0L;
        int currentLevel = profile.get("current_level") != null ? ((Number) profile.get("current_level")).intValue()
                : 1;
        long npBalance = user.get("np_balance") != null ? ((Number) user.get("np_balance")).longValue() : 0L;
        String selectedTheme = profile.get("selected_theme") != null ? (String) profile.get("selected_theme")
                : "DEFAULT";
        boolean themeUnlocked = profile.get("theme_unlocked") != null && (Boolean) profile.get("theme_unlocked");
        boolean openToWork = profile.get("open_to_work") != null && (Boolean) profile.get("open_to_work");
        Map<String, Object> socialLinks = parseJsonMap(getJsonString(profile.get("social_links")));
        int exportCount = profile.get("export_count") != null ? ((Number) profile.get("export_count")).intValue() : 0;
        boolean isExported = isExported(profile);
        boolean hasUnpublishedChanges = isExported && hasUnpublishedChanges(profile);

        return new PortfolioResponse(
                displayName,
                headline,
                schoolName,
                location,
                bio,
                skills,
                skillDetails,
                avatarConfig,
                avatarUrl,
                publicSlug,
                coverBannerUrl,
                coverBannerPos,
                experiences,
                credentials,
                onboardingCompleted,
                reputationScore,
                totalExp,
                currentLevel,
                npBalance,
                selectedTheme,
                themeUnlocked,
                openToWork,
                socialLinks,
                legalConsentService.latestAcceptedVersion(userId),
                isExported,
                exportCount,
                hasUnpublishedChanges);
    }

    /**
     * Giữ {@code profiles.avatar_url} khớp với ảnh mà nhà cung cấp đăng nhập xã
     * hội đang cấp.
     *
     * Người dùng tạo trước khi tính năng này có mặt thì cột đang null, còn ảnh
     * Google thì đổi URL theo thời gian — nên đồng bộ tại đây, ngay lúc đọc hồ
     * sơ, thay vì chỉ ghi một lần lúc khởi tạo tài khoản. Câu UPDATE có điều
     * kiện nên không ghi gì khi giá trị đã đúng.
     *
     * @param stored giá trị đang lưu trong DB
     * @return URL nên dùng để hiển thị, hoặc null nếu không có ảnh nào
     */
    private String syncSocialAvatar(UUID userId, String stored) {
        String fromToken = currentUserService.avatarUrlFromToken();
        if (fromToken == null || fromToken.equals(stored)) {
            return stored;
        }
        jdbcTemplate.update("""
                update profiles
                set avatar_url = :avatarUrl, updated_at = now()
                where user_id = :userId and avatar_url is distinct from :avatarUrl
                """, Map.of("userId", userId, "avatarUrl", fromToken));
        return fromToken;
    }

    /**
     * Bảo đảm hồ sơ luôn có đường dẫn công khai dạng chữ.
     *
     * Link cũ là UUID ({@code /portfolio/view/9f3a1c...}) — không ai muốn dán
     * thứ đó vào bio. Người dùng cũ có {@code public_slug} đang null, nên sinh
     * ngay lúc đọc hồ sơ thay vì bắt họ tự đặt trước khi có link dùng được.
     * Sau đó họ vẫn đổi được bằng {@link #updatePublicSlug(String)}.
     *
     * @param stored slug đang lưu; trả lại luôn nếu đã có
     * @return slug dùng được
     */
    private String ensurePublicSlug(UUID userId, String stored, String displayName) {
        if (stored != null && !stored.isBlank()) {
            return stored;
        }

        String base = Slugs.slugify(displayName);
        if (base.length() < Slugs.MIN_LENGTH || Slugs.isReserved(base)) {
            base = "np-" + base; // tên quá ngắn hoặc trùng từ giữ chỗ
        }
        if (base.length() < Slugs.MIN_LENGTH) {
            base = "ung-vien"; // tên toàn ký tự đặc biệt
        }

        String slug = claimFirstFreeSlug(userId, base);
        log.info("Sinh public_slug '{}' cho user {}", slug, userId);
        return slug;
    }

    /**
     * Thử {@code base}, rồi {@code base-2}, {@code base-3}… cho tới khi ghi được.
     *
     * Dựa vào unique index {@code ux_profiles_public_slug} làm trọng tài thay vì
     * kiểm tra trước rồi ghi sau: hai người trùng tên đăng nhập cùng lúc thì
     * cách kiểm-tra-trước vẫn có thể cùng thấy slug trống và cùng ghi.
     */
    private String claimFirstFreeSlug(UUID userId, String base) {
        for (int suffix = 1; suffix <= 50; suffix++) {
            String candidate = suffix == 1 ? base : base + "-" + suffix;
            if (candidate.length() > Slugs.MAX_LENGTH) {
                candidate = candidate.substring(candidate.length() - Slugs.MAX_LENGTH);
            }
            try {
                int updated = jdbcTemplate.update("""
                        update profiles
                        set public_slug = :slug, updated_at = now()
                        where user_id = :userId and public_slug is null
                        """, Map.of("userId", userId, "slug", candidate));
                if (updated > 0) {
                    return candidate;
                }
                // 0 dòng = một request song song vừa đặt slug; đọc lại giá trị đó.
                return jdbcTemplate.queryForObject(
                        "select public_slug from profiles where user_id = :userId",
                        Map.of("userId", userId), String.class);
            } catch (org.springframework.dao.DuplicateKeyException e) {
                // slug đã có người dùng — thử hậu tố kế tiếp
            }
        }
        // Rất khó xảy ra: rơi về chuỗi ngẫu nhiên để hồ sơ vẫn có link.
        String fallback = base + "-" + UUID.randomUUID().toString().substring(0, 6);
        jdbcTemplate.update("""
                update profiles set public_slug = :slug, updated_at = now()
                where user_id = :userId and public_slug is null
                """, Map.of("userId", userId, "slug", fallback));
        return fallback;
    }

    /**
     * Người dùng tự đổi đường dẫn công khai của mình.
     *
     * @throws AppException 400 nếu sai định dạng, 409 nếu đã có người khác dùng
     */
    @Transactional
    public String updatePublicSlug(String rawSlug) {
        UUID userId = currentUserService.getCurrentUser().appUserId();
        String slug = rawSlug == null ? "" : rawSlug.trim().toLowerCase(java.util.Locale.ROOT);

        String error = Slugs.validationError(slug);
        if (error != null) {
            throw new AppException(HttpStatus.BAD_REQUEST, error);
        }

        try {
            int updated = jdbcTemplate.update("""
                    update profiles
                    set public_slug = :slug, updated_at = now()
                    where user_id = :userId
                    """, Map.of("userId", userId, "slug", slug));
            if (updated == 0) {
                throw new ResourceNotFoundException("Không tìm thấy hồ sơ để cập nhật.");
            }
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new AppException(HttpStatus.CONFLICT,
                    "Đường dẫn \"" + slug + "\" đã có người sử dụng. Vui lòng chọn tên khác.");
        }
        return slug;
    }

    /** Hồ sơ công khai tra theo slug. Dùng cho đường dẫn {@code /p/{slug}}. */
    public PublicPortfolioResponse getPortfolioBySlug(String slug) {
        String normalized = slug == null ? "" : slug.trim().toLowerCase(java.util.Locale.ROOT);
        UUID userId;
        try {
            userId = jdbcTemplate.queryForObject(
                    "select user_id from profiles where public_slug = :slug",
                    Map.of("slug", normalized), UUID.class);
        } catch (EmptyResultDataAccessException e) {
            throw new ResourceNotFoundException("Không tìm thấy portfolio với đường dẫn này.");
        }
        return getPortfolioByUserId(userId);
    }

    /**
     * Website công khai = bản chụp lúc ứng viên bấm "Cập nhật website" (profiles.published_snapshot),
     * không phải dữ liệu đang sửa. Nội dung ứng viên tự viết (giới thiệu, ảnh, kỹ năng, chứng chỉ,
     * giao diện, liên kết...) lấy từ bản chụp; những gì hệ thống tính (RS, EXP, cấp, Premium,
     * kinh nghiệm đã được duyệt) vẫn lấy dữ liệu sống để không lạc hậu.
     * Hồ sơ đã xuất bản từ trước khi có bản chụp: chụp luôn lần đọc đầu tiên.
     */
    public PublicPortfolioResponse getPortfolioByUserId(UUID userId) {
        PublicPortfolioResponse live = buildLivePublicPortfolio(userId); // gồm kiểm tra quyền xem
        if (!live.isExported()) {
            return live;
        }
        String snapshotJson = null;
        try {
            snapshotJson = jdbcTemplate.queryForObject(
                    "select published_snapshot::text from profiles where user_id = :userId",
                    Map.of("userId", userId), String.class);
        } catch (EmptyResultDataAccessException ignored) {
        }
        if (snapshotJson == null || snapshotJson.isBlank()) {
            savePublishedSnapshot(userId, live);
            return live;
        }
        try {
            PublicPortfolioResponse snap = objectMapper.readValue(snapshotJson, PublicPortfolioResponse.class);
            return new PublicPortfolioResponse(
                    snap.name(), snap.headline(), snap.school(), snap.location(), snap.bio(),
                    snap.skills(), snap.skillDetails(), snap.avatar(),
                    snap.avatarUrl(), snap.coverBannerUrl(), snap.coverBannerPos(),
                    live.experiences(), snap.credentials(),
                    live.reputationScore(), live.totalExp(), live.currentLevel(),
                    snap.selectedTheme(), snap.themeUnlocked(),
                    snap.openToWork(), snap.socialLinks(), live.isPremium(),
                    true);
        } catch (Exception e) {
            log.warn("Bản chụp website của {} hỏng, dùng dữ liệu sống: {}", userId, e.getMessage());
            return live;
        }
    }

    private void savePublishedSnapshot(UUID userId, PublicPortfolioResponse snapshot) {
        try {
            jdbcTemplate.update("""
                    update profiles set published_snapshot = cast(:json as jsonb)
                    where user_id = :userId
                    """, Map.of("json", objectMapper.writeValueAsString(snapshot), "userId", userId));
        } catch (Exception e) {
            log.warn("Không lưu được bản chụp website của {}: {}", userId, e.getMessage());
        }
    }

    private static boolean hasUnpublishedChanges(Map<String, Object> profile) {
        Object edited = profile.get("content_updated_at");
        Object published = profile.get("last_exported_at");
        if (!(edited instanceof java.util.Date e) || !(published instanceof java.util.Date p)) {
            return false;
        }
        return e.after(p);
    }

    private PublicPortfolioResponse buildLivePublicPortfolio(UUID userId) {
        Map<String, Object> userRow;
        try {
            // Public view: never read the wallet — npBalance is private.
            userRow = jdbcTemplate.queryForMap("""
                    select u.display_name
                    from app_users u
                    where u.id = :userId
                    """, Map.of("userId", userId));
        } catch (EmptyResultDataAccessException e) {
            throw new ResourceNotFoundException("Không tìm thấy người dùng.");
        }

        String displayName = (String) userRow.get("display_name");

        Map<String, Object> profile;
        try {
            profile = jdbcTemplate.queryForMap(
                    """
                            select id, headline, bio, location, school_id, avatar_config, avatar_url,
                                   cover_banner_url, cover_banner_pos, credentials::text as credentials,
                                   onboarding_completed, reputation_score, total_exp, current_level, selected_theme, theme_unlocked,
                                   open_to_work, social_links::text as social_links, is_public,
                                   export_count, last_exported_at
                            from profiles where user_id = :userId
                            """,
                    Map.of("userId", userId));
        } catch (EmptyResultDataAccessException e) {
            throw new ResourceNotFoundException("Không tìm thấy hồ sơ ứng viên.");
        }

        boolean isPublic = profile.get("is_public") == null || (Boolean) profile.get("is_public");
        if (!isPublic) {
            // Private portfolio: the share link is otherwise unauthenticated
            // (permitAll), so only let it through for the owner previewing
            // their own link, or a business/admin who legitimately needs to
            // review this candidate (e.g. an applicant) regardless of the
            // public-sharing toggle.
            boolean allowed = currentUserService.tryGetCurrentUser()
                    .map(me -> me.appUserId().equals(userId)
                            || me.roles().contains("admin")
                            || me.roles().contains("employer_free")
                            || me.roles().contains("employer_premium")
                            || me.roles().contains("organizer"))
                    .orElse(false);
            if (!allowed) {
                throw new com.nextplease.backend.exception.AppException(
                        org.springframework.http.HttpStatus.FORBIDDEN,
                        "Portfolio này đang được đặt ở chế độ riêng tư.");
            }
        }

        UUID profileId = (UUID) profile.get("id");
        String headline = (String) profile.get("headline");
        String bio = (String) profile.get("bio");
        String location = (String) profile.get("location");
        UUID schoolId = (UUID) profile.get("school_id");

        String schoolName = "";
        if (schoolId != null) {
            try {
                schoolName = jdbcTemplate.queryForObject("""
                        select name from schools where id = :schoolId
                        """, Map.of("schoolId", schoolId), String.class);
            } catch (EmptyResultDataAccessException ignored) {
            }
        }

        Map<String, Object> avatarConfig = parseJsonMap(getJsonString(profile.get("avatar_config")));
        // Public view: strip the uploaded certificate file (fileData) and its name —
        // these are private documents (e.g. CV/credential PDFs) that must not be
        // exposed
        // to strangers. Keep only the displayable metadata (name, issuer, issuedAt).
        List<CredentialDto> credentials = parseCredentialsJson(getJsonString(profile.get("credentials"))).stream()
                .map(c -> new CredentialDto(c.id(), c.name(), c.issuer(), c.issuedAt(), null, null, null))
                .toList();

        List<String> skills = jdbcTemplate.query("""
                select s.name from skills s
                join profile_skills ps on ps.skill_id = s.id
                where ps.profile_id = :profileId
                """, Map.of("profileId", profileId), (rs, rowNum) -> rs.getString("name"));

        List<SkillItemDto> skillDetails = jdbcTemplate.query(
                """
                        select s.name, coalesce(s.category, 'TECH') as category, coalesce(ps.proficiency_level, 'INTERMEDIATE') as proficiency_level
                        from skills s
                        join profile_skills ps on ps.skill_id = s.id
                        where ps.profile_id = :profileId
                        order by ps.created_at asc
                        """,
                Map.of("profileId", profileId), (rs, rowNum) -> new SkillItemDto(
                        rs.getString("name"),
                        rs.getString("category"),
                        rs.getString("proficiency_level")));

        /*
         * Chỉ hiển thị các kinh nghiệm / dự án ĐÃ ĐƯỢC DUYỆT (APPROVED).
         * Các mục chờ duyệt (PENDING) hoặc từ chối (REJECTED) KHÔNG hiển thị trên portfolio công khai.
         */
        List<ExperienceDto> experiences = jdbcTemplate.query(
                """
                        select id, project_name, position, description, started_at, ended_at, started_at_has_day, ended_at_has_day,
                               proof_images::text as proof_images,
                               category, role_level, proof_link, verification_status from experiences
                        where profile_id = :profileId
                          and verification_status = 'APPROVED'
                        order by created_at asc
                        """,
                Map.of("profileId", profileId), (rs, rowNum) -> new ExperienceDto(
                        rs.getString("id"),
                        rs.getString("position"),
                        rs.getString("project_name"),
                        rs.getString("description"),
                        ExperienceDates.format(rs.getDate("started_at"), rs.getBoolean("started_at_has_day")),
                        ExperienceDates.format(rs.getDate("ended_at"), rs.getBoolean("ended_at_has_day")),
                        deserializeImages(rs.getString("proof_images")),
                        rs.getString("category"),
                        rs.getString("role_level"),
                        rs.getString("proof_link"),
                        true,
                        ExperienceRewards.expFor(rs.getString("category")),
                        ExperienceRewards.rsFor(rs.getString("role_level"))));

        int reputationScore = profile.get("reputation_score") != null
                ? ((Number) profile.get("reputation_score")).intValue()
                : 0;
        long totalExp = profile.get("total_exp") != null ? ((Number) profile.get("total_exp")).longValue() : 0L;
        int currentLevel = profile.get("current_level") != null ? ((Number) profile.get("current_level")).intValue()
                : 1;
        String selectedTheme = profile.get("selected_theme") != null ? (String) profile.get("selected_theme")
                : "DEFAULT";
        boolean themeUnlocked = profile.get("theme_unlocked") != null && (Boolean) profile.get("theme_unlocked");
        boolean openToWork = profile.get("open_to_work") != null && (Boolean) profile.get("open_to_work");
        Map<String, Object> socialLinks = parseJsonMap(getJsonString(profile.get("social_links")));

        /*
         * Premium nằm ở app_users chứ không phải profiles, nên phải truy vấn
         * riêng. Hỏng thì coi như không có Premium: một huy hiệu thiếu còn hơn
         * cả trang hồ sơ công khai chết vì một truy vấn phụ.
         */
        boolean isPremium = false;
        try {
            Boolean p = jdbcTemplate.queryForObject(
                    "select premium_until > now() from app_users where id = :userId",
                    Map.of("userId", userId), Boolean.class);
            isPremium = Boolean.TRUE.equals(p);
        } catch (Exception e) {
            log.warn("Không đọc được premium_until của {}: {}", userId, e.getMessage());
        }

        return new PublicPortfolioResponse(
                displayName, headline, schoolName, location, bio,
                skills, skillDetails, avatarConfig,
                (String) profile.get("avatar_url"),
                (String) profile.get("cover_banner_url"),
                (String) profile.get("cover_banner_pos"),
                experiences, credentials,
                reputationScore, totalExp, currentLevel,
                selectedTheme, themeUnlocked,
                openToWork, socialLinks, isPremium,
                isExported(profile));
    }

    /** Cùng một quy tắc cho trang của chủ hồ sơ và trang công khai. */
    private static boolean isExported(Map<String, Object> profile) {
        Object count = profile.get("export_count");
        return count != null && ((Number) count).intValue() > 0 && profile.get("last_exported_at") != null;
    }

    @Transactional
    public void updatePortfolio(PortfolioRequest request, boolean isDraft) {
        UUID supabaseUserId = getCurrentUserSupabaseId();

        // 1. Find user ID
        UUID userId;
        try {
            userId = jdbcTemplate.queryForObject("""
                    select id from app_users where supabase_user_id = :supabaseUserId
                    """, Map.of("supabaseUserId", supabaseUserId), UUID.class);
        } catch (EmptyResultDataAccessException e) {
            // User does not exist locally -> JIT Provisioning (OAuth flow fallback)
            Map<String, Object> claims = getJwtClaims();
            Object emailObj = claims.get("email");
            String email = emailObj instanceof String ? (String) emailObj : "";
            if (email.isBlank()) {
                throw new ResourceNotFoundException("Tài khoản người dùng chưa được khởi tạo.");
            }

            String displayName = "";
            Object userMetadata = claims.get("user_metadata");
            if (userMetadata instanceof Map<?, ?> metadataMap) {
                Object fullName = metadataMap.get("full_name");
                if (fullName instanceof String fullNameStr) {
                    displayName = fullNameStr;
                }
            }
            if (displayName.isBlank()) {
                Object nameObj = claims.get("name");
                if (nameObj instanceof String nameStr) {
                    displayName = nameStr;
                }
            }
            if (displayName.isBlank()) {
                displayName = email.split("@")[0];
            }

            String provider = "supabase";
            Object appMetadata = claims.get("app_metadata");
            if (appMetadata instanceof Map<?, ?> appMetadataMap) {
                Object providerObj = appMetadataMap.get("provider");
                if (providerObj instanceof String providerStr && !providerStr.isBlank()) {
                    provider = providerStr;
                }
            }

            Map<String, Object> newUser;
            try {
                com.nextplease.backend.entity.AppUser provisioned = userJitProvisioningService.provisionLocalUserJit(
                        supabaseUserId, email, displayName, provider, currentUserService.avatarUrlFromToken());
                newUser = Map.of(
                        "id", provisioned.getId(),
                        "display_name", provisioned.getDisplayName(),
                        "email", provisioned.getEmail(),
                        "np_balance", 0L);
            } catch (org.springframework.dao.DataIntegrityViolationException dive) {
                log.info(
                        "Concurrent JIT provisioning detected in ProfileService.updatePortfolio for user {}. Fetching existing user details.",
                        supabaseUserId);
                newUser = jdbcTemplate.queryForMap("""
                        select u.id, u.display_name, u.email, coalesce(w.np_balance, 0) as np_balance
                        from app_users u
                        left join wallets w on w.user_id = u.id
                        where u.supabase_user_id = :supabaseUserId
                        """, Map.of("supabaseUserId", supabaseUserId));
            }
            userId = (UUID) newUser.get("id");
        }

        // 2. Find profile ID or create if not exists; capture current onboarding state
        UUID profileId;
        boolean wasOnboardingCompleted;
        try {
            Map<String, Object> profileRow = jdbcTemplate.queryForMap("""
                    select id, onboarding_completed from profiles where user_id = :userId
                    """, Map.of("userId", userId));
            profileId = (UUID) profileRow.get("id");
            wasOnboardingCompleted = Boolean.TRUE.equals(profileRow.get("onboarding_completed"));
        } catch (EmptyResultDataAccessException e) {
            profileId = UUID.randomUUID();
            wasOnboardingCompleted = false;
            jdbcTemplate.update("""
                    insert into profiles (id, user_id, headline, visibility)
                    values (:id, :userId, 'Ứng viên Fonlio', '{}'::jsonb)
                    """, Map.of("id", profileId, "userId", userId));
        }

        // 3. Update display name in app_users
        jdbcTemplate.update("""
                update app_users set display_name = :displayName, updated_at = now() where id = :userId
                """, Map.of("displayName", request.name().trim(), "userId", userId));

        // 4. Resolve School ID
        UUID schoolId = null;
        if (request.school() != null && !request.school().trim().isEmpty()) {
            String cleanSchool = request.school().trim();
            try {
                schoolId = jdbcTemplate.queryForObject("""
                        select id from schools where lower(name) = lower(:schoolName)
                        """, Map.of("schoolName", cleanSchool), UUID.class);
            } catch (EmptyResultDataAccessException e) {
                // Create new school
                schoolId = UUID.randomUUID();
                jdbcTemplate.update("""
                        insert into schools (id, name, verification_status, created_at, updated_at)
                        values (:id, :name, 'ACTIVE', now(), now())
                        """, Map.of("id", schoolId, "name", cleanSchool));
            }
        }

        // 5. Serialize JSON columns
        String avatarConfigJson = serializeJson(request.avatar() != null ? request.avatar() : Map.of());
        String credentialsJson = serializeJson(request.credentials() != null ? request.credentials() : List.of());
        String socialLinksJson = serializeJson(request.socialLinks() != null ? request.socialLinks() : Map.of());

        // 6. Update profile columns
        jdbcTemplate.update("""
                update profiles set
                    headline = :headline,
                    bio = :bio,
                    location = :location,
                    school_id = :schoolId,
                    avatar_config = cast(:avatarConfig as jsonb),
                    credentials = cast(:credentials as jsonb),
                    open_to_work = :openToWork,
                    social_links = cast(:socialLinks as jsonb),
                    cover_banner_url = :coverBannerUrl,
                    cover_banner_pos = :coverBannerPos,
                    /* coalesce chứ không gán thẳng: client cũ không gửi
                       trường này, gán thẳng là xoá trắng giao diện họ đã
                       chọn mỗi lần họ lưu hồ sơ. */
                    selected_theme = coalesce(:selectedTheme, selected_theme),
                    onboarding_completed = case when :isDraft = true then onboarding_completed else true end,
                    content_updated_at = now(),
                    updated_at = now()
                where id = :profileId
                """, new MapSqlParameterSource()
                .addValue("headline", request.headline())
                .addValue("bio", request.bio())
                .addValue("location", request.location())
                .addValue("schoolId", schoolId)
                .addValue("avatarConfig", avatarConfigJson)
                .addValue("credentials", credentialsJson)
                .addValue("openToWork", request.openToWork() != null && request.openToWork())
                .addValue("socialLinks", socialLinksJson)
                .addValue("coverBannerUrl", blankToNull(request.coverBannerUrl()))
                .addValue("coverBannerPos", blankToNull(request.coverBannerPos()))
                .addValue("selectedTheme", normalizeTheme(request.selectedTheme()))
                .addValue("profileId", profileId)
                .addValue("isDraft", isDraft));

        // 7. Update skills
        List<String> skillsBefore = currentSkillNames(profileId);
        updateProfileSkills(profileId, request.skills());
        List<String> skillsAfter = currentSkillNames(profileId);

        // 8. Update experiences
        List<Map<String, Object>> addedExperiences = updateExperiences(profileId, request.experiences());

        // Nhật ký hoạt động cho admin (tab Nhật ký): chỉ ghi khi có thay đổi thật.
        logPortfolioActivity(userId, profileId, isDraft, wasOnboardingCompleted,
                skillsBefore, skillsAfter, addedExperiences, request);

        // 9. +5 RS once when onboarding flips from false → true
        if (!isDraft && !wasOnboardingCompleted) {
            reputationService.addReputation(profileId, configService.getInt("rs_onboarding", 5), "ONBOARDING_COMPLETED",
                    "profile", profileId);
        }
    }

    /**
     * Danh sách mã giao diện frontend thật sự dựng được. Một mã lạ lọt vào
     * cột này thì trang hồ sơ rơi về giao diện mặc định — không vỡ, nhưng
     * người dùng chọn một đằng thấy một nẻo, nên chặn ngay ở đây.
     */
    // Phải khớp PORTFOLIO_THEMES ở FE (src/constants/portfolioThemes.js). Mã không có ở đây
    // bị normalizeTheme() trả null và coalesce giữ theme cũ — người dùng chọn theme mới,
    // lưu, trả phí cập nhật website mà trang vẫn hiện theme cũ, không báo lỗi gì.
    private static final List<String> THEME_CODES = List.of("FOMLIO", "NHO_NEON", "PURPLE_AURA");

    private String normalizeTheme(String raw) {
        if (raw == null || raw.isBlank())
            return null;
        String code = raw.trim().toUpperCase();
        return THEME_CODES.contains(code) ? code : null;
    }

    private void updateProfileSkills(UUID profileId, List<String> skillNames) {
        if (skillNames == null || skillNames.isEmpty()) {
            jdbcTemplate.update("delete from profile_skills where profile_id = :profileId",
                    Map.of("profileId", profileId));
            return;
        }

        List<UUID> skillIds = new ArrayList<>();
        for (String skillName : skillNames) {
            if (skillName.trim().isEmpty())
                continue;
            String cleanSkill = skillName.trim();
            String normalized = cleanSkill.toLowerCase();
            UUID skillId;
            try {
                skillId = jdbcTemplate.queryForObject("""
                        select id from skills where lower(name) = :normalized
                        """, Map.of("normalized", normalized), UUID.class);
            } catch (EmptyResultDataAccessException e) {
                skillId = UUID.randomUUID();
                jdbcTemplate.update("""
                        insert into skills (id, name, normalized_name)
                        values (:id, :name, :normalized)
                        """, Map.of("id", skillId, "name", cleanSkill, "normalized", normalized));
            }
            skillIds.add(skillId);
        }

        if (skillIds.isEmpty()) {
            jdbcTemplate.update("delete from profile_skills where profile_id = :profileId",
                    Map.of("profileId", profileId));
            return;
        }

        // Delete skills not in the update request
        jdbcTemplate.update("""
                delete from profile_skills where profile_id = :profileId and skill_id not in (:skillIds)
                """, Map.of("profileId", profileId, "skillIds", skillIds));

        // Insert / update skills
        for (UUID skillId : skillIds) {
            jdbcTemplate.update("""
                    insert into profile_skills (profile_id, skill_id, proficiency_level)
                    values (:profileId, :skillId, 'BEGINNER')
                    on conflict (profile_id, skill_id) do nothing
                    """, Map.of("profileId", profileId, "skillId", skillId));
        }
    }

    /**
     * Upsert experiences for a profile WITHOUT disturbing already-reviewed rows.
     *
     * Why not delete-all + re-insert: experiences are the source of awarded EXP/RS
     * (idempotency is keyed on the row id). Re-creating rows with new ids on every
     * portfolio save (incl. draft autosave) would (a) reset APPROVED rows to
     * PENDING,
     * (b) let the same achievement be re-approved → double-count EXP/RS, and
     * (c) wipe experiences submitted via the separate Credential form. So:
     * - existing row (id is a known UUID) → UPDATE content only; never touch
     * verification_status / verified_by / points.
     * - new row → INSERT as PENDING.
     * - removed row → DELETE only if still PENDING; reviewed rows are kept so
     * awarded points/history stay consistent.
     */
    /** Trả về các kinh nghiệm/dự án vừa được THÊM MỚI (title, organization) để ghi nhật ký. */
    private List<Map<String, Object>> updateExperiences(UUID profileId, List<ExperienceDto> experiences) {
        List<Map<String, Object>> added = new ArrayList<>();
        java.util.List<Map<String, Object>> existingRows = jdbcTemplate.queryForList(
                "select id, verification_status, source from experiences where profile_id = :profileId",
                Map.of("profileId", profileId));
        Map<UUID, String> existingStatus = new HashMap<>();
        // Rows submitted via the dashboard "Nộp minh chứng" form are tagged
        // source='CREDENTIAL'. Track them so a Portfolio save can never delete
        // them — even if the client sends a stale list that omits them.
        java.util.Set<UUID> credentialOwned = new java.util.HashSet<>();
        for (Map<String, Object> row : existingRows) {
            UUID id = (UUID) row.get("id");
            existingStatus.put(id, (String) row.get("verification_status"));
            if ("CREDENTIAL".equals(row.get("source"))) {
                credentialOwned.add(id);
            }
        }

        java.util.Set<UUID> keptIds = new java.util.HashSet<>();
        java.util.List<ExperienceDto> list = experiences == null ? java.util.List.of() : experiences;

        for (ExperienceDto exp : list) {
            if ((exp.title() == null || exp.title().trim().isEmpty()) &&
                    (exp.organization() == null || exp.organization().trim().isEmpty())) {
                continue; // Skip empty records
            }
            ExperienceDates.Parsed startDate = ExperienceDates.parse(exp.startDate());
            ExperienceDates.Parsed endDate = ExperienceDates.parse(exp.endDate());
            if (ExperienceDates.isInFuture(startDate) || ExperienceDates.isInFuture(endDate)) {
                throw new AppException(HttpStatus.BAD_REQUEST,
                        "Thời gian của kinh nghiệm \"" + exp.title() + "\" không được sau ngày hôm nay.");
            }
            if (ExperienceDates.endsBeforeStart(startDate, endDate)) {
                throw new AppException(HttpStatus.BAD_REQUEST,
                        "Thời gian kết thúc của kinh nghiệm \"" + exp.title() + "\" đang trước thời gian bắt đầu.");
            }
            UUID existingId = tryParseUuid(exp.id());

            MapSqlParameterSource params = new MapSqlParameterSource()
                    .addValue("profileId", profileId)
                    .addValue("organization", exp.organization() == null ? "" : exp.organization().trim())
                    .addValue("title", exp.title() == null ? "" : exp.title().trim())
                    .addValue("description", exp.detail() == null ? "" : exp.detail().trim())
                    .addValue("startDate", ExperienceDates.toSql(startDate))
                    .addValue("endDate", ExperienceDates.toSql(endDate))
                    .addValue("startHasDay", ExperienceDates.hasDay(startDate))
                    .addValue("endHasDay", ExperienceDates.hasDay(endDate))
                    .addValue("proofImages", serializeImages(exp.proofImages()))
                    .addValue("category", sanitizeCategory(exp.category()))
                    .addValue("roleLevel", sanitizeRoleLevel(exp.roleLevel()))
                    .addValue("proofLink", blankToNull(exp.proofLink()));

            UUID idToVerify = null;

            if (existingId != null && existingStatus.containsKey(existingId)) {
                keptIds.add(existingId);
                boolean pending = "PENDING".equals(existingStatus.get(existingId));
                if (pending) {
                    // Still pending review → safe to update everything, including the
                    // category/role_level that decide the EXP/RS to be awarded.
                    jdbcTemplate.update("""
                            update experiences set
                                project_name = :organization,
                                position     = :title,
                                description  = :description,
                                category     = :category,
                                role_level   = :roleLevel,
                                proof_link   = :proofLink,
                                started_at   = :startDate,
                                ended_at     = :endDate,
                                started_at_has_day = :startHasDay,
                                ended_at_has_day   = :endHasDay,
                                proof_images = cast(:proofImages as jsonb),
                                updated_at   = now()
                            where id = :id
                            """, params.addValue("id", existingId));

                    if ((exp.proofImages() != null && !exp.proofImages().isEmpty())
                            || (exp.proofLink() != null && !exp.proofLink().isBlank())) {
                        idToVerify = existingId;
                    }
                } else {
                    // Already reviewed → never change category/role_level (would
                    // misrepresent the already-awarded points). Only edit content.
                    jdbcTemplate.update("""
                            update experiences set
                                project_name = :organization,
                                position     = :title,
                                description  = :description,
                                proof_link   = :proofLink,
                                started_at   = :startDate,
                                ended_at     = :endDate,
                                started_at_has_day = :startHasDay,
                                ended_at_has_day   = :endHasDay,
                                proof_images = cast(:proofImages as jsonb),
                                updated_at   = now()
                            where id = :id
                            """, params.addValue("id", existingId));
                }
            } else {
                UUID newId = UUID.randomUUID();
                jdbcTemplate.update(
                        """
                                insert into experiences (id, profile_id, project_name, position, category, role_level, proof_link, description, started_at, ended_at, started_at_has_day, ended_at_has_day, proof_images, verification_status, source, created_at, updated_at)
                                values (:id, :profileId, :organization, :title, :category, :roleLevel, :proofLink, :description, :startDate, :endDate, :startHasDay, :endHasDay, cast(:proofImages as jsonb), 'PENDING', 'PORTFOLIO', now(), now())
                                """,
                        params.addValue("id", newId));
                Map<String, Object> addedItem = new HashMap<>();
                addedItem.put("title", exp.title() == null ? "" : exp.title().trim());
                addedItem.put("organization", exp.organization() == null ? "" : exp.organization().trim());
                added.add(addedItem);

                if ((exp.proofImages() != null && !exp.proofImages().isEmpty())
                        || (exp.proofLink() != null && !exp.proofLink().isBlank())) {
                    idToVerify = newId;
                }
            }

            // Tự động kích hoạt luồng thẩm định AI nếu dự án có ảnh hoặc link minh chứng
            // PHẢI chạy SAU KHI giao dịch commit: worker chạy ở luồng khác với kết nối DB khác,
            // nếu gọi ngay thì nó không thấy dòng vừa insert ("Không tìm thấy minh chứng"),
            // bỏ cuộc, và minh chứng nằm PENDING chờ Admin dù AI đáng lẽ duyệt trong vài giây.
            if (idToVerify != null && aiVerificationWorker != null) {
                final UUID expId = idToVerify;
                Runnable trigger = () -> {
                    try {
                        aiVerificationWorker.processAsync(expId);
                    } catch (Exception ex) {
                        log.warn("Không thể kích hoạt thẩm định AI cho kinh nghiệm {}", expId, ex);
                    }
                };
                if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                    org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                            new org.springframework.transaction.support.TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    trigger.run();
                                }
                            });
                } else {
                    trigger.run();
                }
            }
        }

        // Không tự động xoá các dòng PENDING/REJECTED khi lưu Portfolio vì Portfolio chỉ hiển thị và sửa các mục APPROVED.
        // Các dòng PENDING được bảo lưu cho luồng thẩm định AI / Ban quản trị duyệt đối soát.
        return added;
    }

    // ------------------------------------------------------------------
    // Nhật ký hoạt động hồ sơ (audit_logs), hiện ở tab Nhật ký của admin
    // ------------------------------------------------------------------

    private List<String> currentSkillNames(UUID profileId) {
        return jdbcTemplate.queryForList("""
                select s.name from profile_skills ps
                join skills s on s.id = ps.skill_id
                where ps.profile_id = :profileId
                order by s.name
                """, Map.of("profileId", profileId), String.class);
    }

    /** Phần tử có trong {@code after} mà không có trong {@code before}, không phân biệt hoa thường. */
    static List<String> addedItems(List<String> before, List<String> after) {
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String b : before) {
            if (b != null) seen.add(b.trim().toLowerCase());
        }
        List<String> out = new ArrayList<>();
        for (String a : after) {
            if (a != null && !a.isBlank() && seen.add(a.trim().toLowerCase())) out.add(a.trim());
        }
        return out;
    }

    /**
     * Hồ sơ "hoàn thiện" khi đủ: tiêu đề, giới thiệu, trường, ít nhất 1 năng lực
     * và ít nhất 1 dự án/kinh nghiệm.
     */
    static boolean isPortfolioComplete(String headline, String bio, String school, int skillCount, int experienceCount) {
        return notBlank(headline) && notBlank(bio) && notBlank(school) && skillCount > 0 && experienceCount > 0;
    }

    private static boolean notBlank(String v) {
        return v != null && !v.isBlank();
    }

    private void audit(UUID userId, String action, String entityType, UUID entityId, Map<String, Object> metadata) {
        jdbcTemplate.update("""
                insert into audit_logs (actor_user_id, action, entity_type, entity_id, metadata)
                values (:userId, :action, :entityType, :entityId, cast(:metadata as jsonb))
                """, new MapSqlParameterSource()
                .addValue("userId", userId)
                .addValue("action", action)
                .addValue("entityType", entityType)
                .addValue("entityId", entityId)
                .addValue("metadata", serializeJson(metadata == null ? Map.of() : metadata)));
    }

    private void logPortfolioActivity(UUID userId, UUID profileId, boolean isDraft, boolean wasOnboardingCompleted,
            List<String> skillsBefore, List<String> skillsAfter,
            List<Map<String, Object>> addedExperiences, PortfolioRequest request) {
        // 1) Tạo hồ sơ: lần lưu chính thức đầu tiên (cùng mốc cộng RS onboarding)
        if (!isDraft && !wasOnboardingCompleted) {
            audit(userId, "profile.created", "profile", profileId, Map.of());
        }

        // 2) Điền / sửa năng lực
        List<String> skillsAdded = addedItems(skillsBefore, skillsAfter);
        List<String> skillsRemoved = addedItems(skillsAfter, skillsBefore);
        if (!skillsAdded.isEmpty() || !skillsRemoved.isEmpty()) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("added", skillsAdded);
            meta.put("removed", skillsRemoved);
            meta.put("total", skillsAfter.size());
            audit(userId, "profile.skills_updated", "profile", profileId, meta);
        }

        // 3) Thêm dự án / kinh nghiệm
        for (Map<String, Object> exp : addedExperiences) {
            audit(userId, "profile.experience_added", "profile", profileId, exp);
        }

        // 4) Hoàn thiện portfolio: ghi một lần cho mỗi người
        Integer experienceCount = jdbcTemplate.queryForObject(
                "select count(*) from experiences where profile_id = :profileId",
                Map.of("profileId", profileId), Integer.class);
        int expCount = experienceCount == null ? 0 : experienceCount;
        if (isPortfolioComplete(request.headline(), request.bio(), request.school(), skillsAfter.size(), expCount)) {
            Integer already = jdbcTemplate.queryForObject("""
                    select count(*) from audit_logs where actor_user_id = :userId and action = 'profile.completed'
                    """, Map.of("userId", userId), Integer.class);
            if (already == null || already == 0) {
                audit(userId, "profile.completed", "profile", profileId,
                        Map.of("skills", skillsAfter.size(), "experiences", expCount));
            }
        }
    }

    private UUID tryParseUuid(String value) {
        if (value == null || value.isBlank())
            return null;
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            return null; // FE-generated numeric ids for brand-new rows → treat as insert
        }
    }

    private static final java.util.Set<String> VALID_CATEGORIES = java.util.Set.of(
            "CLUB_SMALL", "SCHOOL_CAMPAIGN", "COMPANY_PROJECT", "SHORT_INTERNSHIP", "FREELANCE_GIG");

    /** Default unknown/blank categories to the smallest reward tier (defensive). */
    private static String sanitizeCategory(String category) {
        return category != null && VALID_CATEGORIES.contains(category) ? category : "CLUB_SMALL";
    }

    private static String sanitizeRoleLevel(String roleLevel) {
        return "LEADER".equals(roleLevel) ? "LEADER" : "MEMBER";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    // Proof images: clamp to 6 non-blank entries, store as a jsonb array string
    // (null if none).
    private String serializeImages(java.util.List<String> images) {
        if (images == null || images.isEmpty())
            return null;
        java.util.List<String> clean = images.stream().filter(s -> s != null && !s.isBlank()).limit(6).toList();
        if (clean.isEmpty())
            return null;
        try {
            return objectMapper.writeValueAsString(clean);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private java.util.List<String> deserializeImages(String json) {
        if (json == null || json.isBlank())
            return java.util.List.of();
        try {
            return objectMapper.readValue(json,
                    new com.fasterxml.jackson.core.type.TypeReference<java.util.List<String>>() {
                    });
        } catch (Exception e) {
            return java.util.List.of();
        }
    }

    private String serializeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize object to JSON: {}", value, e);
            return "{}";
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.trim().isEmpty() || json.equals("{}")) {
            return new HashMap<>();
        }
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (JsonProcessingException e) {
            log.error("Failed to parse JSON map: {}", json, e);
            return new HashMap<>();
        }
    }

    private List<CredentialDto> parseCredentialsJson(String json) {
        if (json == null || json.trim().isEmpty() || json.equals("[]")) {
            return new ArrayList<>();
        }
        try {
            return objectMapper.readValue(json,
                    objectMapper.getTypeFactory().constructCollectionType(List.class, CredentialDto.class));
        } catch (JsonProcessingException e) {
            log.error("Failed to parse credentials JSON: {}", json, e);
            return new ArrayList<>();
        }
    }

    private String getJsonString(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String) {
            return (String) value;
        }
        if (value.getClass().getName().equals("org.postgresql.util.PGobject")) {
            try {
                return (String) value.getClass().getMethod("getValue").invoke(value);
            } catch (Exception e) {
                log.error("Failed to extract JSON string via reflection", e);
            }
        }
        return value.toString();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> getJwtClaims() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken jwtAuthenticationToken) {
            return jwtAuthenticationToken.getToken().getClaims();
        }

        if (jwtEnabled) {
            return Map.of();
        }

        HttpServletRequest request = getCurrentRequest();
        if (request != null) {
            String authHeader = request.getHeader("Authorization");
            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                String token = authHeader.substring(7);
                try {
                    String[] parts = token.split("\\.");
                    if (parts.length >= 2) {
                        String payloadJson = new String(Base64.getUrlDecoder().decode(parts[1]));
                        return objectMapper.readValue(payloadJson, Map.class);
                    }
                } catch (Exception e) {
                    log.warn("Failed to parse JWT token manually from header: {}", e.getMessage());
                }
            }
        }
        return Map.of();
    }

    /**
     * Xuất portfolio thành website công khai.
     * Lần xuất đầu tiên là MIỄN PHÍ (0 NP); từ lần thứ 2 trở đi mới tính phí cập nhật snapshot (portfolio_export_fee_np, mặc định 1.000 Điểm).
     */
    @Transactional
    public Map<String, Object> exportPortfolioWebsite() {
        UUID userId = currentUserService.getCurrentUser().appUserId();

        // 1. Kiểm tra số lần xuất trước đó: Lần đầu tiên là MIỄN PHÍ (0 NP), từ lần 2 mới trừ điểm
        Integer exportCount = 0;
        try {
            exportCount = jdbcTemplate.queryForObject(
                    "select coalesce(export_count, 0) from profiles where user_id = :userId",
                    Map.of("userId", userId), Integer.class);
        } catch (Exception ignored) {}
        if (exportCount == null) exportCount = 0;

        boolean isFirstExport = (exportCount == 0);
        int fee = isFirstExport ? 0 : configService.getInt("portfolio_export_fee_np", 1000);
        // Đại sứ thương hiệu: 0 NP (xem AmbassadorService).
        fee = ambassadorService.waiveFee(userId, fee);

        // Lock wallet
        Map<String, Object> wallet;
        try {
            wallet = jdbcTemplate.queryForMap(
                    "select id, np_balance from wallets where user_id = :userId for update",
                    Map.of("userId", userId));
        } catch (EmptyResultDataAccessException e) {
            throw new AppException(HttpStatus.NOT_FOUND, "Không tìm thấy ví của bạn.");
        }

        int currentBalance = ((Number) wallet.get("np_balance")).intValue();
        if (fee > 0 && currentBalance < fee) {
            throw new AppException(HttpStatus.PAYMENT_REQUIRED,
                    String.format(
                            "Số dư Điểm không đủ để cập nhật website. Cần %,d Điểm, hiện tại bạn có %,d Điểm. Vui lòng nạp thêm.",
                            fee, currentBalance),
                    "INSUFFICIENT_NP");
        }

        int balanceAfter = fee > 0 ? (currentBalance - fee) : currentBalance;
        UUID walletId = (UUID) wallet.get("id");

        if (fee > 0) {
            jdbcTemplate.update("""
                    update wallets
                    set np_balance = :balanceAfter, updated_at = now()
                    where id = :walletId
                    """, Map.of("balanceAfter", balanceAfter, "walletId", walletId));

            jdbcTemplate.update("""
                    insert into wallet_transactions (
                        wallet_id, amount_np, balance_after_np, transaction_type, reason
                    ) values (
                        :walletId, :amount, :balanceAfter, 'PORTFOLIO_EXPORT_FEE', :reason
                    )
                    """, Map.of(
                    "walletId", walletId,
                    "amount", -fee,
                    "balanceAfter", balanceAfter,
                    "reason", "Phí cập nhật snapshot Portfolio website công khai"));
        }

        // Update profile
        jdbcTemplate.update("""
                update profiles
                set is_public = true,
                    last_exported_at = now(),
                    export_count = coalesce(export_count, 0) + 1,
                    updated_at = now()
                where user_id = :userId
                """, Map.of("userId", userId));

        // Chụp hồ sơ lúc này làm nội dung website công khai (xem getPortfolioByUserId).
        // last_exported_at vừa đặt now() ở trên: lần sửa trước đó coi như đã lên web.
        savePublishedSnapshot(userId, buildLivePublicPortfolio(userId));

        // Get public slug or user id
        String publicSlug = null;
        try {
            publicSlug = jdbcTemplate.queryForObject(
                    "select public_slug from profiles where user_id = :userId",
                    Map.of("userId", userId), String.class);
        } catch (Exception ignored) {
        }

        String publicUrl = publicSlug != null && !publicSlug.isBlank()
                ? "/p/" + publicSlug
                : "/portfolio/view/" + userId;

        log.info("[ProfileService] User {} exported portfolio website (isFirstExport={}, fee={}, url={})",
                userId, isFirstExport, fee, publicUrl);

        // 5) Xuất bản portfolio
        audit(userId, "portfolio.published", "app_user", userId, Map.of(
                "first_export", isFirstExport,
                "fee_np", fee,
                "public_url", publicUrl));

        return Map.of(
                "success", true,
                "isFirstExport", isFirstExport,
                "exportCount", exportCount + 1,
                "feeDeducted", fee,
                "balanceAfter", balanceAfter,
                "publicUrl", publicUrl,
                "publicSlug", publicSlug != null ? publicSlug : "",
                "exportedAt", java.time.OffsetDateTime.now().toString(),
                "message", isFirstExport
                        ? "Chúc mừng! Bạn đã xuất bản Website Portfolio lần đầu hoàn toàn miễn phí!"
                        : "Cập nhật snapshot Website Portfolio thành công!");
    }
}
