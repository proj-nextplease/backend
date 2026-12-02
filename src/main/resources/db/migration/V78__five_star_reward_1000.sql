-- Thưởng cho ứng viên khi được đánh giá 5 sao: 2.000 NP -> 1.000 NP.
-- Chỉ áp dụng cho đánh giá mới; NP đã thưởng trước đó không thu hồi.
update system_configs
set value_int  = 1000,
    updated_at = now()
where config_key = 'five_star_reward_np';
