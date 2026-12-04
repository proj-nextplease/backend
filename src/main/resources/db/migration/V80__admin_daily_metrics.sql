-- Lịch sử chỉ số ứng viên cho tab "Quản lý người dùng" của admin.
--
-- Trước đây profiles chỉ lưu trạng thái hiện tại (onboarding_completed đúng/sai,
-- last_exported_at = lần xuất GẦN NHẤT, last_active_date bị ghi đè mỗi ngày), nên
-- không biết được ngày trước đó có bao nhiêu người. Từ migration này:
--   1. profiles ghi thêm thời điểm hoàn tất hồ sơ và lần xuất portfolio đầu tiên;
--   2. admin_daily_metrics giữ mỗi ngày một dòng số liệu (AdminMetricsSnapshotService).

alter table profiles
    add column if not exists onboarding_completed_at timestamptz,
    add column if not exists first_exported_at timestamptz;

-- Ai mới xuất đúng một lần thì lần đầu chính là lần gần nhất: điền được chính xác.
-- Người xuất từ hai lần trở lên thì không biết lần đầu, để trống.
update profiles
set first_exported_at = last_exported_at
where first_exported_at is null
  and export_count = 1
  and last_exported_at is not null;

-- Trigger thay vì sửa từng chỗ ghi profiles: mọi đường cập nhật đều được đóng dấu.
create or replace function profiles_stamp_milestones() returns trigger
language plpgsql as $$
begin
    if new.onboarding_completed is true
       and new.onboarding_completed_at is null
       and (tg_op = 'INSERT' or old.onboarding_completed is distinct from true) then
        new.onboarding_completed_at := now();
    end if;

    if new.first_exported_at is null
       and new.last_exported_at is not null
       and coalesce(new.export_count, 0) > 0
       and (tg_op = 'INSERT' or coalesce(old.export_count, 0) = 0) then
        new.first_exported_at := new.last_exported_at;
    end if;

    return new;
end;
$$;

drop trigger if exists trg_profiles_stamp_milestones on profiles;
create trigger trg_profiles_stamp_milestones
    before insert or update on profiles
    for each row execute function profiles_stamp_milestones();

-- Một dòng mỗi ngày (giờ Việt Nam). Cột null = ngày đó không có số liệu cho chỉ số này.
-- is_estimate = true: dòng điền bù cho những ngày trước khi bắt đầu chụp, chỉ có
-- số ứng viên và số tối thiểu đã xuất portfolio.
create table if not exists admin_daily_metrics (
    metric_date  date primary key,
    candidates   integer,
    onboarded    integer,
    exported     integer,
    active_7d    integer,
    is_estimate  boolean not null default false,
    captured_at  timestamptz not null default now()
);
