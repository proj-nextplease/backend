package com.nextplease.backend.service;

import com.nextplease.backend.exception.AppException;
import com.nextplease.backend.exception.ResourceNotFoundException;
import com.nextplease.backend.util.ExperienceDates;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Manages the "Proof of Work" credential submission and verification flow.
 *
 * Submit → PENDING → Admin approves → APPROVED + EXP/RS awarded
 *                  → Admin rejects  → REJECTED + reason stored
 *
 * EXP per category: CLUB_SMALL=100, SCHOOL_CAMPAIGN=300, others=500
 * RS per role_level: MEMBER=+5, LEADER=+10
 */
@Service
public class CredentialService {

    private static final Logger log = LoggerFactory.getLogger(CredentialService.class);


    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final ReputationService reputationService;
    private final ExpService expService;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    private final NotificationService notificationService;
    private final ConfigService configService;
    private final GamificationService gamificationService;
    private final ContentModerationService moderationService;
    private final AiVerificationWorker aiVerificationWorker;

    public CredentialService(
            NamedParameterJdbcTemplate jdbcTemplate,
            ReputationService reputationService,
            ExpService expService,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper,
            NotificationService notificationService,
            ConfigService configService,
            GamificationService gamificationService,
            ContentModerationService moderationService,
            AiVerificationWorker aiVerificationWorker
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.reputationService = reputationService;
        this.expService = expService;
        this.objectMapper = objectMapper;
        this.notificationService = notificationService;
        this.configService = configService;
        this.gamificationService = gamificationService;
        this.moderationService = moderationService;
        this.aiVerificationWorker = aiVerificationWorker;
    }

    /** Resolve the app_users id that owns a profile (notification recipient). */
    private UUID profileOwnerUserId(UUID profileId) {
        try {
            return jdbcTemplate.queryForObject(
                    "select user_id from profiles where id = :id", Map.of("id", profileId), UUID.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** Candidate submits a proof-of-work experience for review. */
    @Transactional
    public Map<String, Object> submit(UUID userId, SubmitCredentialRequest req) {
        validateCategory(req.category());
        validateRoleLevel(req.roleLevel());
        ExperienceDates.Parsed startedAt = parseSubmittedDate(req.startedAt(), "Thời gian bắt đầu");
        ExperienceDates.Parsed endedAt = parseSubmittedDate(req.endedAt(), "Thời gian kết thúc");
        validateSubmittedDates(startedAt, endedAt);

        UUID profileId = getProfileIdOrThrow(userId);

        // ── CHỐNG SPAM CLICK DỒN DẬP TRƯỚC KHI AI XỬ LÝ ──────────────────
        // Chỉ chặn nếu người dùng bấm nộp liên tục cùng 1 tên hoạt động trong khi bản ghi trước VẪN ĐANG PENDING CHỜ DUYỆT
        String cleanProjectName = req.projectName() != null ? req.projectName().trim() : "";
        List<Map<String, Object>> pendingSameName = jdbcTemplate.queryForList("""
                select id from experiences
                where profile_id = :profileId
                  and lower(trim(project_name)) = lower(:projectName)
                  and verification_status = 'PENDING'
                  and deleted_at is null
                """, Map.of("profileId", profileId, "projectName", cleanProjectName));

        if (!pendingSameName.isEmpty()) {
            throw new AppException(HttpStatus.CONFLICT,
                    "Minh chứng cho hoạt động \"" + cleanProjectName + "\" đang trong hàng chờ thẩm định. Vui lòng chờ kết quả trước khi gửi tiếp.");
        }

        // Tính proofHash nếu có để hỗ trợ truy vết
        String proofHash = computeProofHash(req.proofLink(), req.proofImages());

        UUID expId = jdbcTemplate.queryForObject("""
                insert into experiences (
                    profile_id, project_name, position, category, role_level,
                    description, proof_link, proof_images, proof_hash, started_at, ended_at,
                    started_at_has_day, ended_at_has_day,
                    verification_status, source, content_flag, ai_status, created_at, updated_at
                ) values (
                    :profileId, :projectName, :position, :category, :roleLevel,
                    :description, :proofLink, :proofImages::jsonb, :proofHash,
                    :startedAt, :endedAt, :startHasDay, :endHasDay,
                    'PENDING', 'CREDENTIAL', :contentFlag, 'PENDING', now(), now()
                )
                returning id
                """, new MapSqlParameterSource()
                .addValue("contentFlag", moderationService.containsProfanity(
                        req.projectName() + " " + req.position() + " " + req.description()))
                .addValue("profileId", profileId)
                .addValue("projectName", req.projectName())
                .addValue("position", req.position())
                .addValue("category", req.category())
                .addValue("roleLevel", req.roleLevel())
                .addValue("description", req.description())
                .addValue("proofLink", req.proofLink())
                .addValue("proofImages", serializeImages(req.proofImages()))
                .addValue("proofHash", proofHash)
                .addValue("startedAt", ExperienceDates.toSql(startedAt))
                .addValue("endedAt", ExperienceDates.toSql(endedAt))
                .addValue("startHasDay", ExperienceDates.hasDay(startedAt))
                .addValue("endHasDay", ExperienceDates.hasDay(endedAt)),
                UUID.class);

        log.info("[CredentialService] User {} submitted credential, experienceId={}, category={}, role={}",
                userId, expId, req.category(), req.roleLevel());

        // Nhật ký hoạt động cho admin: cùng mã với lúc thêm kinh nghiệm ở trang Portfolio
        jdbcTemplate.update("""
                insert into audit_logs (actor_user_id, action, entity_type, entity_id, metadata)
                values (:userId, 'profile.experience_added', 'experience', :expId,
                        jsonb_build_object('title', cast(:title as text), 'organization', cast(:organization as text), 'source', 'CREDENTIAL'))
                """, new MapSqlParameterSource()
                .addValue("userId", userId)
                .addValue("expId", expId)
                .addValue("title", req.position() == null ? "" : req.position().trim())
                .addValue("organization", cleanProjectName));

        notificationService.notifyAdmins("EXPERIENCE_PENDING",
                "Minh chứng mới chờ xác thực",
                "Có kinh nghiệm \"" + req.position() + "\" vừa được nộp vào hàng chờ xác thực.",
                "/nextplease-admin-portal/b2b-reviews");

        // Kích hoạt AI Hybrid thẩm định bất đồng bộ sau khi transaction đã commit
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    aiVerificationWorker.processAsync(expId);
                }
            });
        } else {
            aiVerificationWorker.processAsync(expId);
        }

        return Map.of("experienceId", expId, "status", "PENDING", "aiStatus", "PENDING");
    }

    public List<Map<String, Object>> getMySubmissions(UUID userId) {
        UUID profileId = getProfileIdOrThrow(userId);
        return jdbcTemplate.queryForList("""
                select id, project_name, position, category, role_level,
                       description, proof_link, proof_images::text as proof_images, verification_status,
                       reject_reason, started_at, ended_at, created_at,
                       express_verification as "expressVerification",
                       ai_status as "aiStatus",
                       ai_verdict as "aiVerdict",
                       ai_confidence_score as "aiConfidenceScore",
                       ai_feedback as "aiFeedback",
                       verified_by_type as "verifiedByType"
                from experiences
                where profile_id = :profileId
                  and deleted_at is null
                order by created_at desc
                """, Map.of("profileId", profileId));
    }

    /** Admin approves an experience — awards EXP and RS in the same transaction. */
    @Transactional
    public void approve(UUID experienceId, UUID adminUserId, String note) {
        Map<String, Object> exp = lockAndGetExperience(experienceId);
        requireStatus(exp, "PENDING");

        UUID profileId = (UUID) exp.get("profile_id");
        String category = (String) exp.get("category");
        String roleLevel = (String) exp.get("role_level");

        int expPoints = ExperienceRewards.expFor(category);
        int rsPoints = ExperienceRewards.rsFor(roleLevel);
        String reasonCode = "EXPERIENCE_APPROVED_" + category;

        // Mark experience approved
        jdbcTemplate.update("""
                update experiences
                set verification_status = 'APPROVED',
                    verified_by         = :adminUserId,
                    verified_at         = now(),
                    verified_by_type    = coalesce(verified_by_type, case when :adminUserId = '00000000-0000-0000-0000-0000000000a1'::uuid then 'AI' else 'ADMIN' end),
                    reject_reason       = null,
                    updated_at          = now()
                where id = :id
                """, Map.of("id", experienceId, "adminUserId", adminUserId));

        // Award EXP — idempotent: source = experience
        expService.addExp(profileId, expPoints, reasonCode, "experience", experienceId);

        // Award RS — idempotent: source = experience
        reputationService.addReputation(profileId, rsPoints, reasonCode, "experience", experienceId);

        // Log the review decision
        writeReview(experienceId, adminUserId, "APPROVED", note);

        log.info("[CredentialService] Admin {} approved experience {} → +{} EXP, +{} RS, profile {}",
                adminUserId, experienceId, expPoints, rsPoints, profileId);

        UUID ownerUserId = profileOwnerUserId(profileId);
        notificationService.notify(ownerUserId, "EXPERIENCE_APPROVED",
                "Kinh nghiệm đã được xác thực ✅",
                "Hoạt động \"" + exp.get("project_name") + "\" của bạn đã được duyệt thành công: +" + expPoints + " EXP, +" + rsPoints + " RS.",
                "/candidates/dashboard/credentials", true);

        // Nhiệm vụ tuần "minh chứng được duyệt" chỉ tính khi admin DUYỆT (non-blocking).
        try {
            gamificationService.recordEvent(ownerUserId, "SUBMIT_PROOF", 1);
        } catch (Exception ignored) {
            // Gamification không bao giờ được phép làm hỏng luồng duyệt.
        }
    }

    /** Admin rejects an experience. */
    @Transactional
    public void reject(UUID experienceId, UUID adminUserId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new AppException(HttpStatus.BAD_REQUEST, "Lý do từ chối không được để trống.");
        }

        Map<String, Object> exp = lockAndGetExperience(experienceId);
        requireStatus(exp, "PENDING");

        jdbcTemplate.update("""
                update experiences
                set verification_status = 'REJECTED',
                    verified_by         = :adminUserId,
                    verified_at         = now(),
                    verified_by_type    = coalesce(verified_by_type, case when :adminUserId = '00000000-0000-0000-0000-0000000000a1'::uuid then 'AI' else 'ADMIN' end),
                    reject_reason       = :reason,
                    updated_at          = now()
                where id = :id
                """, Map.of("id", experienceId, "adminUserId", adminUserId, "reason", reason));

        writeReview(experienceId, adminUserId, "REJECTED", reason);

        log.info("[CredentialService] Admin {} rejected experience {} reason={}",
                adminUserId, experienceId, reason);

        // Refund the Express Verification fee if it was paid — the express promise (verify
        // in 24h) cannot be honored for a rejected experience, so the NP is returned.
        boolean refunded = refundExpressFeeIfPaid(experienceId, exp);

        UUID ownerUserId = profileOwnerUserId((UUID) exp.get("profile_id"));
        String refundNote = refunded
                ? " Phí Xác thực nhanh đã được hoàn lại vào ví NP của bạn."
                : "";
        notificationService.notify(ownerUserId, "EXPERIENCE_REJECTED",
                "Kinh nghiệm chưa được duyệt",
                "Minh chứng cho hoạt động \"" + exp.get("project_name") + "\" của bạn bị từ chối. Lý do: " + reason + refundNote,
                "/candidates/dashboard/credentials", true);
    }

    /**
     * Refunds the Express Verification fee (idempotent) when a paid experience is rejected.
     * Returns true if a refund was actually credited.
     */
    private boolean refundExpressFeeIfPaid(UUID experienceId, Map<String, Object> exp) {
        Object expressRaw = exp.get("express_verification");
        boolean wasExpress = expressRaw instanceof Boolean b && b;
        if (!wasExpress) return false;

        /* Hoàn ĐÚNG số đã trả, đọc từ chính giao dịch trừ phí, không lấy giá
           hiện hành trong cấu hình. Đại sứ thương hiệu được miễn phí (giao dịch
           0 NP) mà hoàn theo giá cấu hình là cộng không cho họ 15.000 NP; admin
           đổi giá sau khi người dùng đã trả cũng làm hoàn lệch. */
        Integer paid = jdbcTemplate.query(
                "select -amount_np from wallet_transactions where idempotency_key = :ikey and amount_np < 0",
                Map.of("ikey", "express_" + experienceId),
                rs -> rs.next() ? rs.getInt(1) : null);
        if (paid == null || paid <= 0) return false;
        int price = paid;
        UUID profileId = (UUID) exp.get("profile_id");
        UUID ownerUserId = profileOwnerUserId(profileId);
        if (ownerUserId == null) return false;

        try {
            Map<String, Object> wallet = jdbcTemplate.queryForMap(
                    "select id, np_balance from wallets where user_id = :userId for update",
                    Map.of("userId", ownerUserId));
            int balance = ((Number) wallet.get("np_balance")).intValue();
            int newBalance = balance + price;

            // Idempotent: unique idempotency_key prevents double refund for the same experience.
            int inserted = jdbcTemplate.update("""
                    insert into wallet_transactions (wallet_id, amount_np, balance_after_np, transaction_type, reason, source_type, source_id, idempotency_key)
                    values (:walletId, :amount, :balanceAfter, 'REFUND', :reason, 'experience', :sourceId, :ikey)
                    on conflict (idempotency_key) where idempotency_key is not null do nothing
                    """, new MapSqlParameterSource()
                    .addValue("walletId", wallet.get("id"))
                    .addValue("amount", price)
                    .addValue("balanceAfter", newBalance)
                    .addValue("reason", String.format("Hoàn phí Xác thực nhanh (kinh nghiệm bị từ chối): %s", exp.get("project_name")))
                    .addValue("sourceId", experienceId)
                    .addValue("ikey", "express_refund_" + experienceId));

            if (inserted == 0) {
                // Already refunded previously — do not credit again.
                return false;
            }

            jdbcTemplate.update("update wallets set np_balance = :balance, updated_at = now() where id = :walletId",
                    Map.of("balance", newBalance, "walletId", wallet.get("id")));

            log.info("[CredentialService] Refunded {} NP express fee for rejected experience {} to user {}",
                    price, experienceId, ownerUserId);
            return true;
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            log.warn("[CredentialService] Cannot refund express fee — wallet not found for user {}", ownerUserId);
            return false;
        }
    }

    /** Admin fetch: all PENDING experiences across all users (newest first). */
    public List<Map<String, Object>> getPendingQueue(UUID currentAdminId) {
        return jdbcTemplate.queryForList("""
                select e.id,
                       e.project_name,
                       e.position,
                       e.category,
                       e.role_level,
                       e.description,
                       e.proof_link,
                       -- Ảnh minh chứng là data URL base64 (có thể vài MB/ảnh). Danh sách
                       -- chỉ trả số lượng; ảnh được tải riêng khi admin mở chi tiết qua
                       -- getProofImages() để tránh đốt egress Supabase mỗi lần tải hàng chờ.
                       -- Cột generated (V73): đọc số đếm mà không phải giải nén proof_images.
                       e.proof_image_count as "proofImageCount",
                       e.verification_status,
                       e.started_at,
                       e.ended_at,
                       e.created_at,
                       e.express_verification as "expressVerification",
                       e.content_flag as "contentFlag",
                       e.ai_status as "aiStatus",
                       e.ai_verdict as "aiVerdict",
                       e.ai_confidence_score as "aiConfidenceScore",
                       e.ai_feedback as "aiFeedback",
                       e.ai_analysis_data as "aiAnalysisData",
                       e.verified_by_type as "verifiedByType",
                       u.email         as candidate_email,
                       u.display_name  as candidate_name,
                       p.reputation_score,
                       p.total_exp,
                       p.current_level,
                       ar.claimed_by_admin_id as "claimedByAdminId",
                       admin_u.display_name as "claimedByAdminName",
                       (ar.claimed_by_admin_id is not null and ar.claimed_by_admin_id = :me) as "claimedByMe",
                       ar.claimed_at as "claimedAt",
                       ar.internal_notes as "internalNotes"
                from experiences e
                join profiles p on p.id = e.profile_id
                join app_users u on u.id = p.user_id
                left join admin_reviews ar on ar.item_id = e.id and ar.item_type = 'EXPERIENCE'
                left join app_users admin_u on ar.claimed_by_admin_id = admin_u.id
                where e.verification_status = 'PENDING'
                  and e.deleted_at is null
                order by e.express_verification desc, e.created_at asc
                """, Map.of("me", currentAdminId));
    }

    /** Admin fetch: ALL submissions across all users, every status (newest first). */
    public List<Map<String, Object>> getAllSubmissions(UUID currentAdminId) {
        return jdbcTemplate.queryForList("""
                select e.id,
                       e.project_name,
                       e.position,
                       e.category,
                       e.role_level,
                       e.description,
                       e.proof_link,
                       -- Ảnh minh chứng là data URL base64 (có thể vài MB/ảnh). Danh sách
                       -- chỉ trả số lượng; ảnh được tải riêng khi admin mở chi tiết qua
                       -- getProofImages() để tránh đốt egress Supabase mỗi lần tải hàng chờ.
                       -- Cột generated (V73): đọc số đếm mà không phải giải nén proof_images.
                       e.proof_image_count as "proofImageCount",
                       e.verification_status,
                       e.reject_reason,
                       e.verified_at,
                       e.started_at,
                       e.ended_at,
                       e.created_at,
                       e.express_verification as "expressVerification",
                       e.content_flag as "contentFlag",
                       e.ai_status as "aiStatus",
                       e.ai_verdict as "aiVerdict",
                       e.ai_confidence_score as "aiConfidenceScore",
                       e.ai_feedback as "aiFeedback",
                       e.ai_analysis_data as "aiAnalysisData",
                       e.verified_by_type as "verifiedByType",
                       u.email         as candidate_email,
                       u.display_name  as candidate_name,
                       p.reputation_score,
                       p.total_exp,
                       p.current_level,
                       ar.claimed_by_admin_id as "claimedByAdminId",
                       admin_u.display_name as "claimedByAdminName",
                       (ar.claimed_by_admin_id is not null and ar.claimed_by_admin_id = :me) as "claimedByMe",
                       ar.claimed_at as "claimedAt",
                       ar.internal_notes as "internalNotes"
                from experiences e
                join profiles p on p.id = e.profile_id
                join app_users u on u.id = p.user_id
                left join admin_reviews ar on ar.item_id = e.id and ar.item_type = 'EXPERIENCE'
                left join app_users admin_u on ar.claimed_by_admin_id = admin_u.id
                where e.deleted_at is null
                order by e.created_at desc
                """, Map.of("me", currentAdminId));
    }

    /** Admin fetch: proof images (data URLs / hosted URLs) of ONE experience. */
    public List<String> getProofImages(UUID experienceId) {
        List<String> rows = jdbcTemplate.queryForList("""
                select proof_images::text
                from experiences
                where id = :id and deleted_at is null
                """, Map.of("id", experienceId), String.class);
        if (rows.isEmpty()) {
            throw new AppException(HttpStatus.NOT_FOUND, "Không tìm thấy minh chứng.");
        }
        String raw = rows.get(0);
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node = objectMapper.readTree(raw);
            if (!node.isArray()) {
                return List.of();
            }
            List<String> images = new java.util.ArrayList<>();
            node.forEach(n -> {
                if (n.isTextual() && !n.asText().isBlank()) {
                    images.add(n.asText());
                }
            });
            return images;
        } catch (Exception e) {
            log.warn("[CredentialService] Cannot parse proof_images of experience {}", experienceId);
            return List.of();
        }
    }

    // ── private helpers ──────────────────────────────────────────────────────

    private UUID getProfileIdOrThrow(UUID userId) {
        try {
            return jdbcTemplate.queryForObject(
                    "select id from profiles where user_id = :userId",
                    Map.of("userId", userId), UUID.class);
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            throw new ResourceNotFoundException("Hồ sơ ứng viên không tồn tại.");
        }
    }

    private Map<String, Object> lockAndGetExperience(UUID experienceId) {
        try {
            return jdbcTemplate.queryForMap(
                    "select * from experiences where id = :id for update",
                    Map.of("id", experienceId));
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            throw new ResourceNotFoundException("Minh chứng không tồn tại: " + experienceId);
        }
    }

    private void requireStatus(Map<String, Object> exp, String expected) {
        String current = (String) exp.get("verification_status");
        if (!expected.equals(current)) {
            throw new AppException(HttpStatus.CONFLICT,
                    "Minh chứng không ở trạng thái " + expected + " (hiện tại: " + current + ").");
        }
    }

    private void validateCategory(String category) {
        if (!ExperienceRewards.isValidCategory(category)) {
            throw new AppException(HttpStatus.BAD_REQUEST,
                    "Loại hình không hợp lệ: " + category +
                    ". Cho phép: " + String.join(", ", ExperienceRewards.categories()));
        }
    }

    private void validateRoleLevel(String roleLevel) {
        if (!ExperienceRewards.isValidRole(roleLevel)) {
            throw new AppException(HttpStatus.BAD_REQUEST,
                    "Vai trò không hợp lệ: " + roleLevel + ". Cho phép: MEMBER, LEADER");
        }
    }

    private void writeReview(UUID experienceId, UUID reviewerId, String decision, String note) {
        jdbcTemplate.update("""
                insert into verification_reviews (experience_id, reviewer_user_id, decision, note)
                values (:experienceId, :reviewerId, :decision, :note)
                """, Map.of(
                "experienceId", experienceId,
                "reviewerId", reviewerId,
                "decision", decision,
                "note", note != null ? note : ""
        ));
    }

    private static void validateSubmittedDates(ExperienceDates.Parsed startDate, ExperienceDates.Parsed endDate) {
        if (ExperienceDates.isInFuture(startDate)) {
            throw new AppException(HttpStatus.BAD_REQUEST, "Thời gian bắt đầu không được sau ngày hôm nay.");
        }
        if (ExperienceDates.isInFuture(endDate)) {
            throw new AppException(HttpStatus.BAD_REQUEST, "Thời gian kết thúc không được sau ngày hôm nay.");
        }
        if (ExperienceDates.endsBeforeStart(startDate, endDate)) {
            throw new AppException(HttpStatus.BAD_REQUEST, "Thời gian kết thúc không được trước thời gian bắt đầu.");
        }
    }

    /**
     * Web gửi {@code yyyy-MM-dd}; app di động bản cũ cũng gửi {@code yyyy-MM-dd},
     * web bản cũ gửi {@code yyyy-MM} (chỉ tháng) — nhận cả hai.
     */
    private static ExperienceDates.Parsed parseSubmittedDate(String value, String fieldLabel) {
        if (value == null || value.isBlank()) return null;
        ExperienceDates.Parsed parsed = ExperienceDates.parse(value);
        if (parsed == null) {
            throw new AppException(HttpStatus.BAD_REQUEST, fieldLabel + " không hợp lệ. Vui lòng nhập theo dạng dd/mm/yyyy.");
        }
        return parsed;
    }

    /** Immutable record used as request DTO inside this service. */
    public record SubmitCredentialRequest(
            String projectName,
            String position,
            String category,
            String roleLevel,
            String description,
            String proofLink,
            java.util.List<String> proofImages,
            String startedAt,
            String endedAt
    ) {}

    private String computeProofHash(String proofLink, List<String> proofImages) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            boolean hasData = false;

            if (proofLink != null && !proofLink.isBlank()) {
                String normalizedLink = proofLink.trim().toLowerCase();
                // Loại bỏ params thừa và trailing slash
                if (normalizedLink.contains("?")) {
                    normalizedLink = normalizedLink.substring(0, normalizedLink.indexOf("?"));
                }
                while (normalizedLink.endsWith("/")) {
                    normalizedLink = normalizedLink.substring(0, normalizedLink.length() - 1);
                }
                md.update(normalizedLink.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                hasData = true;
            }

            if (proofImages != null && !proofImages.isEmpty()) {
                for (String img : proofImages) {
                    if (img == null || img.isBlank()) continue;
                    String s = img.trim();
                    if (s.startsWith("data:") && s.contains(";base64,")) {
                        s = s.substring(s.indexOf(";base64,") + 8);
                    }
                    // Băm một phần nội dung ảnh
                    byte[] sample = s.substring(0, Math.min(s.length(), 2048)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    md.update(sample);
                    hasData = true;
                }
            }

            if (!hasData) return null;

            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("[CredentialService] Không thể tính proof hash: {}", e.getMessage());
            return null;
        }
    }

    private String serializeImages(java.util.List<String> images) {
        if (images == null || images.isEmpty()) return null;
        java.util.List<String> clean = images.stream()
                .filter(s -> s != null && !s.isBlank())
                .limit(6)
                .toList();
        if (clean.isEmpty()) return null;
        try { return objectMapper.writeValueAsString(clean); } catch (Exception e) { return null; }
    }
}
