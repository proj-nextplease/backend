-- Điền profiles.onboarding_completed_at (thêm ở V80) cho những người hoàn tất hồ sơ
-- trước khi có cột này. Nguồn: lần cộng RS "ONBOARDING_COMPLETED" — ProfileService cộng
-- đúng một lần, ngay khi onboarding_completed chuyển false → true (có từ 17/06/2026).
-- Ai hoàn tất mà không có sự kiện này thì để trống: không đoán ngày.
update profiles p
set onboarding_completed_at = ev.first_at
from (
    select profile_id, min(created_at) as first_at
    from reputation_events
    where reason_code = 'ONBOARDING_COMPLETED'
    group by profile_id
) ev
where ev.profile_id = p.id
  and p.onboarding_completed is true
  and p.onboarding_completed_at is null;
