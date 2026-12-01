-- Đánh dấu tổ chức test: vẫn đăng nhập và dùng được, nhưng bị ẩn khỏi
-- danh bạ đối tác, danh sách việc làm/nhiệm vụ công khai và các danh sách,
-- số liệu ở trang admin.
alter table companies add column if not exists is_test boolean not null default false;

-- Nhóm xác nhận ngày 01/12/2026: mọi tổ chức đăng ký tới hết ngày này đều là
-- tài khoản test của nhóm. Tổ chức đăng ký sau đó mặc định là thật.
update companies set is_test = true
where created_at <= timestamptz '2026-12-01 23:59:59+07';

create index if not exists idx_companies_is_test on companies(is_test);
