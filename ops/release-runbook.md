# Vận hành Checkout

## Trước rollout

1. Ghi SHA của từng service, image digest, phiên bản Flyway và bản sao lưu đã kiểm khả năng khôi phục.
2. Triển khai Order trước Checkout. Xác nhận Flyway Order V010 tạo `checkout_creation_fences`, thử create/replay/abort cùng group và kiểm tra phiên bản Order cũ không bị ảnh hưởng bởi bảng mới.
3. Kiểm tra Gateway xác thực JWT RS256, issuer/audience/expiry, xóa actor và service-token do client gửi, inject actor sau xác thực và thêm `X-Gateway-Service-Token` từ secret. Chặn mọi `/api/v1/internal/**` và `/internal/**` ở Gateway. Admin mutation cần quyền và MFA step-up đã xác minh. Kiểm cả trường hợp token hết hạn và header giả.
4. Đặt `APP_ENV=production` cho production, cấu hình secret, URL nội bộ, carrier thật và khóa quote. Chỉ dùng MOCK tại môi trường cho phép. Giới hạn mạng để client không truy cập trực tiếp Checkout.
5. Scrape `/actuator/prometheus` qua mạng nội bộ với `X-Internal-Service-Token`. Cài rules `checkout-alerts.yml`, kiểm tra đích nhận cảnh báo và thử cảnh báo trên staging.

## Đối soát và replay

1. Dùng `checkout_group_id` tra trạng thái Checkout, Order, Payment, Inventory và voucher. So sánh tổng tiền VND, reservation từng đơn con, trạng thái thanh toán và invoice theo hợp đồng. Lưu bằng chứng đã lọc PII trong hệ thống vận hành được phép.
2. Kiểm `checkout_groups`, `checkout_saga_steps` và `outbox_events` bằng quyền đọc. Xác định lỗi upstream, lease, số lần thử và trạng thái DLQ. Xác nhận Order create/abort fence trước khi xử lý reservation còn giữ.
3. Sau khi sửa nguyên nhân, dùng `POST /api/v1/internal/recovery/groups/{id}/replay` hoặc `POST /api/v1/internal/recovery/outbox/{id}/replay` với token nội bộ và quyền vận hành. Kiểm tra `queued`, theo dõi worker và đối soát lại. Replay có thể phát trùng sự kiện, consumer phải deduplicate theo event ID.
4. Nếu vẫn lệch, dừng replay, chuyển owner của service liên quan. Không chỉnh trực tiếp số tiền hoặc xóa lịch sử saga.

## Canary và rollback

1. Chạy smoke COD và VNPAY ở staging với dữ liệu dùng riêng. Xác nhận thanh toán, commit kho, invoice và Kafka. Kiểm thử mất response, hủy và restart.
2. Canary Checkout với tỷ lệ nhỏ, theo dõi latency, lỗi 5xx, backlog, DLQ và trạng thái đối soát. Khi vượt ngưỡng, ngừng tăng traffic và chuyển về image trước.
3. Giữ worker phiên bản tương thích để hoàn tất saga đang chạy. Rollback ứng dụng theo thứ tự Checkout rồi Order sau khi hết yêu cầu phụ thuộc. V010 là migration bổ sung bảng, giữ bảng khi rollback. Không chạy undo/drop khi còn saga hoặc fence. Với thay đổi schema phá vỡ tương thích, lập kế hoạch restore đã thử trên bản sao và đối soát dữ liệu phát sinh.

Ngưỡng cảnh báo trong file là giá trị khởi đầu. Owner vận hành cần hiệu chỉnh theo SLO và xác minh đường gửi cảnh báo trước khi mở production.
