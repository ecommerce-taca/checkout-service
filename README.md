# Checkout Service

Giai đoạn 1 tạo nền tảng Java 25, Spring Boot 4, MySQL 8.4, Kafka, Flyway và HTTP health. Các endpoint checkout/voucher được triển khai ở các giai đoạn tiếp theo theo [roadmap](../docs/checkout-docs/docs/roadmap.md).

## Chạy local

1. Tạo file `.env` từ `.env.example`, đặt mật khẩu và token local. File này được Git ignore.
2. Chạy `docker compose --env-file .env up -d`.
3. Dùng `CHECKOUT_DB_URL=jdbc:mysql://localhost:3307/checkoutdb` và các biến môi trường trong `.env.example` khi chạy `mvn spring-boot:run`.
4. Kiểm `GET /health/live` và `GET /health/ready`.

`mvn verify` chạy unit test và integration test với MySQL/Kafka Testcontainers. Docker daemon cần hoạt động. Báo cáo giai đoạn ở `report/` chỉ lưu local và bị Git ignore.

## Security

`/api/v1/internal/**` yêu cầu `X-Internal-Service-Token`. Route business yêu cầu `X-Gateway-Service-Token` từ Gateway đáng tin cậy. Gateway phải xóa các header actor/token do client tự gửi trước khi inject context. Health nằm ngoài `/api/v1`. Không cấu hình token trống ở môi trường chạy.
