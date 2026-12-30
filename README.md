# Checkout Service

Checkout và voucher đã có API preview, đặt hàng, status, quản lý voucher và phục hồi saga. Checkout đọc Cart, Auth, Catalog, Inventory và Shipment, sau đó gọi Order để tạo đơn. Order gọi Payment và quản lý trạng thái đơn, invoice cùng tồn kho sau khi đơn đã tạo. Xem [API](../docs/checkout-docs/docs/api/checkout.md), [integration contract](../docs/checkout-docs/docs/integration-contract.md), [sequence diagram](../docs/checkout-docs/docs/sequence.md) và [runbook](ops/release-runbook.md).

## Chạy local

1. Cài Java 25, Maven và Docker. Tạo `.env` từ `.env.example`. Điền password, token nội bộ khớp từng service và `CHECKOUT_QUOTE_KEY_BASE64` là khóa ngẫu nhiên 32 byte mã hóa Base64. File `.env` được Git ignore.
2. Chạy `docker compose --env-file .env up -d` để khởi động MySQL ở cổng host 3307 và Kafka ở cổng host 9092. Các service Cart, Auth, Catalog, Inventory, Shipment và Order phải có endpoint nội bộ tương ứng và token hợp lệ.
3. Chạy `./scripts/run-local.ps1` trong PowerShell để nạp `.env` và khởi động Checkout. Với shell khác, xuất các biến trong `.env` rồi chạy `mvn spring-boot:run`.
4. Kiểm `GET http://localhost:8080/health/live` và `GET http://localhost:8080/health/ready`. Readiness 200 nghĩa là MySQL và Kafka sẵn sàng. Nó chưa kiểm kết nối tới tất cả service phụ thuộc.

### Kết nối Cart và Inventory ở local

Với Cart chạy bằng Spring Boot mặc định, dùng `CHECKOUT_CART_BASE_URL=http://localhost:1204`.
Với Inventory chạy bằng Compose trong repository inventory-services, dùng
`CHECKOUT_INVENTORY_BASE_URL=http://localhost:8082`. Nếu Checkout chạy trong
Docker, đặt `CHECKOUT_CART_BASE_URL_DOCKER` và `CHECKOUT_INVENTORY_BASE_URL_DOCKER`
theo địa chỉ mà container truy cập được. Có thể dùng các giá trị mặc định
`host.docker.internal` của Compose.

Đặt `CHECKOUT_INVENTORY_INTERNAL_TOKEN` trùng với
`INVENTORY_SECURITY_INTERNAL_TOKEN` của Inventory. Inventory Compose cho phép
ghi đè token qua biến môi trường. Giữ token trong cấu hình bí mật của môi trường.
Sau khi đổi cấu hình, khởi động lại các service liên quan và thử lại
`POST /api/v1/checkout/preview` qua Gateway. Nếu vẫn lỗi, kiểm tra log
Checkout theo host, trạng thái HTTP và mã lỗi. Kiểm tra SKU đã được Inventory
nhận từ Kafka và được người bán nhập tồn kho.

## Chạy Checkout bằng Docker

Sau khi chạy `mvn -B -DskipTests package`, dùng `docker compose --env-file .env --profile app up -d --build`. Checkout được mở tại `http://localhost:8086`. Container dùng MySQL và Kafka trong Compose. URL các service bên ngoài mặc định trỏ tới `host.docker.internal` với cổng ghi trong `docker-compose.yaml`; đổi bằng các biến `CHECKOUT_*_BASE_URL_DOCKER` trong `.env` nếu cần. Kafka có listener nội bộ `kafka:29092` và listener host `localhost:9092`.

Payment và Shipment readiness 200 là tín hiệu của hai service đó. Đặt hàng còn cần Cart, Auth, Catalog, Inventory và Order. Việc Checkout gọi Payment diễn ra qua Order. Để thử API nghiệp vụ trực tiếp ở local, dùng `X-Gateway-Service-Token` và actor headers với dữ liệu test. Khi qua Gateway thật, Gateway phải xác minh JWT và tự tạo các header này.

`mvn verify` chạy unit test và integration test với MySQL/Kafka Testcontainers. Docker daemon cần hoạt động. Báo cáo giai đoạn ở `report/` chỉ lưu local và bị Git ignore.

## Security

`/api/v1/internal/**` yêu cầu `X-Internal-Service-Token`. Route business yêu cầu `X-Gateway-Service-Token` từ Gateway đáng tin cậy. Gateway phải xóa các header actor/token do client tự gửi trước khi inject context. Health nằm ngoài `/api/v1`. Không cấu hình token trống ở môi trường chạy.

Route `/internal/**` cũng cần token nội bộ. Scrape `/actuator/prometheus` với `X-Internal-Service-Token`. Đặt `APP_ENV=production` để bật kiểm tra cấu hình khi khởi động. Xem `ops/checkout-alerts.yml` và `ops/release-runbook.md` để kiểm cảnh báo và phục hồi.
