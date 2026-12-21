# Checkout Service

Checkout và voucher sử dụng Java 25, Spring Boot 4, MySQL 8.4, Kafka và Flyway. Xem [roadmap](../docs/checkout-docs/docs/roadmap.md) và [runbook](ops/release-runbook.md) để chuẩn bị rollout.

## Chạy local

1. Tạo file `.env` từ `.env.example`, đặt mật khẩu và token local. File này được Git ignore.
2. Chạy `docker compose --env-file .env up -d`.
3. Dùng `CHECKOUT_DB_URL=jdbc:mysql://localhost:3307/checkoutdb` và các biến môi trường trong `.env.example` khi chạy `mvn spring-boot:run`.
4. Kiểm `GET /health/live` và `GET /health/ready`.

`mvn verify` chạy unit test và integration test với MySQL/Kafka Testcontainers. Docker daemon cần hoạt động. Báo cáo giai đoạn ở `report/` chỉ lưu local và bị Git ignore.

## Security

`/api/v1/internal/**` yêu cầu `X-Internal-Service-Token`. Route business yêu cầu `X-Gateway-Service-Token` từ Gateway đáng tin cậy. Gateway phải xóa các header actor/token do client tự gửi trước khi inject context. Health nằm ngoài `/api/v1`. Không cấu hình token trống ở môi trường chạy.

Route `/internal/**` cũng cần token nội bộ. Scrape `/actuator/prometheus` với `X-Internal-Service-Token`. Đặt `APP_ENV=production` để bật kiểm tra cấu hình khi khởi động. Xem `ops/checkout-alerts.yml` và `ops/release-runbook.md` để kiểm cảnh báo và phục hồi.
