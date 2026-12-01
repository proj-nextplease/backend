-- V76: Bảng ghi nhận hành vi trên web (tab "GA4" của admin).
-- Tự ghi nhận thay vì dùng Google Analytics: FE gửi sự kiện về BE theo lô.
-- Không lưu IP, không lưu user id: chỉ một client_id ngẫu nhiên sinh ở trình duyệt
-- (đếm người dùng) và session_id (đếm phiên, hết hạn sau 30 phút không hoạt động như GA4).
create table if not exists analytics_events (
    id          bigserial primary key,
    client_id   varchar(64)  not null,
    session_id  varchar(64)  not null,
    event_name  varchar(32)  not null,
    page_path   varchar(300),
    value_num   integer,
    label       varchar(120),
    created_at  timestamptz  not null default now()
);

create index if not exists idx_analytics_events_created on analytics_events (created_at);
create index if not exists idx_analytics_events_name_created on analytics_events (event_name, created_at);
create index if not exists idx_analytics_events_session on analytics_events (session_id);
