-- Website portfolio công khai là BẢN CHỤP lúc ứng viên bấm "Cập nhật website", không phải
-- dữ liệu sống. Trước đây link /p/... đọc thẳng dữ liệu đang sửa: lưu là lên web ngay,
-- còn phí cập nhật website thu tiền mà không làm gì.
--   published_snapshot : JSON hồ sơ công khai tại lần xuất bản gần nhất
--   content_updated_at : lần cuối ứng viên sửa nội dung hồ sơ (để báo "có thay đổi chưa cập nhật")
alter table profiles
    add column if not exists published_snapshot jsonb,
    add column if not exists content_updated_at timestamptz;
