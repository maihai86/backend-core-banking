# backend-core-banking

POC **tự học** cho core banking target architecture. Thiết kế nằm ở repo learning, thư mục `principal-engineer-java-learning/case-studies/designs/core-banking-system/` (nguồn sự thật cho ledger là `01-core-ledger.md`, blueprint POC là `08-poc-blueprint.md`, ADR ở `06-adr.md`). Đây là repo git khác nên chỉ tham chiếu bằng đường dẫn, không phải link. Không phải hệ thống đã chạy production; mọi kết quả đo là *đo trên Docker Compose một máy*.

Repo này là git repo lồng riêng trong `banking_training_new` (repo cha bỏ qua thư mục này).

## Trạng thái

| Phase | Nội dung | Trạng thái |
|---|---|---|
| P0 | Maven multi-module + wrapper, `platform/money`, `platform/test-support`, Postgres 5 DB / 5 role, CI workflow | Xong |
| P1 | `ledger-service`: DDL của 01 qua Liquibase, `post()` bước 1-9, `POST /ledger/entries`, reversal, property test 10k request/seed | Xong |
| P2 | `party-service`, `account-service`, `platform/messaging`; sửa producer Kafka ở `iam-service`, duyệt KYC cho máy dev ở `kyc-service` | Xong; E2E với hai service .NET chạy ngày 23/12/2026 (`docker/e2e-p2.sh`) |
| P3 | `payment-service` (INTERNAL, INBOUND, phí, hạn mức, idempotency), `platform/service-auth`, OAuth2 cho Ledger | Xong (`system-tests`; `docker/e2e-p3.sh` chạy ngày 23/12/2026) |
| P4 | Chuyển ra ngân hàng khác: saga E3 → E4/E5, `rail-simulator`, `system-tests` | Xong (`system-tests`; `docker/e2e-p4.sh` chạy ngày 23/12/2026) |
| P5 | `eod-recon-service`: cut-off, self-check + snapshot, lãi CASA hằng ngày, nhập lãi cuối tháng | Xong (`system-tests`; `docker/e2e-p5.sh` chạy ngày 23/12/2026) |
| P6 | Đối soát sao kê với lệnh, treo suspense (E9), giải treo hai người duyệt (E10) | Xong (`system-tests`; `docker/e2e-p6.sh` chạy ngày 23/12/2026) |

## Yêu cầu

- JDK 25 (Temurin 25), Docker Desktop đang chạy. Maven không bắt buộc, dùng `./mvnw`.

## Chạy

```bash
# Build + toàn bộ test (jOOQ codegen và test đều khởi động Postgres 18 bằng Testcontainers)
./mvnw -B verify

# Postgres (5 database, 5 role, cổng host 55432) và Keycloak realm cbs (cổng 18081) cho chạy tay
docker compose -f docker/compose.yml up -d --wait
bash docker/smoke.sh

# Chạy ledger-service (cổng 8083): app kết nối bằng ledger_svc, Liquibase migrate bằng postgres (profile local)
./mvnw -B install -DskipTests
./mvnw -B -pl ledger-service spring-boot:run -Dspring-boot.run.profiles=local
```

Ghi chú cho Docker Desktop chậm (Windows): `docker/compose.yml` đặt healthcheck `start_period: 120s`; `PostgresContainers` (test-support) dùng startup timeout 3 phút. `./mvnw -B verify` mất khoảng 5-8 phút, gồm `system-tests`: khởi động các jar thật với Postgres, Kafka, Keycloak riêng, cổng ngẫu nhiên, nên chạy được cả khi môi trường dev đang bật (trừ service đang khoá file jar trên Windows).

Ledger chỉ nhận token của `payment-service` (`ledger:post`) và `account-service` (`ledger:accounts`), nên không gọi tay được như ở P1. Thử qua `docker/e2e-p3.sh`.

## Chạy E2E P2

Luồng: `iam-service` đăng ký → `kyc-service` duyệt → `party-service` nâng `T1` → `account-service` mở CASA → ledger account. Lệnh chạy từ thư mục cha `banking_training_new`.

```bash
# Hạ tầng. Nếu cổng 8080 đang bận: export KEYCLOAK_PORT=18080 và đặt Keycloak__Authority tương ứng cho hai service .NET
docker compose -f docker/docker-compose.yml up -d --wait postgres redis kafka
docker compose -f docker/docker-compose.yml up -d keycloak
docker compose -f backend-core-banking/docker/compose.yml up -d --wait
(cd backend-core-banking && ./mvnw -B package -DskipTests)

# kyc-service: appsettings.json trỏ cổng 5433, compose dùng 5432, nên phải ghi đè. Tài khoản dev: docker/README.md
export ConnectionStrings__Default="Host=localhost;Port=5432;Database=kyc_db;Username=kyc_user;Password=<docker/README.md>"
(cd backend-kyc-service && NuGetAudit=false dotnet ef database update --project src/KycService.Infrastructure --startup-project src/KycService.Api)
```

Rồi chạy mỗi service một terminal (`ConnectionStrings__Default` ở trên **chỉ** dành cho `kyc-service`):

```bash
cd backend-iam-service && ASPNETCORE_ENVIRONMENT=Development ASPNETCORE_URLS=http://localhost:63283 dotnet run --no-launch-profile --project src/IamService.Api
cd backend-kyc-service && NuGetAudit=false DevTools__KycApproval=true dotnet run --project src/KycService.Api --launch-profile http
java -jar backend-core-banking/ledger-service/target/ledger-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
java -jar backend-core-banking/party-service/target/party-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
java -jar backend-core-banking/account-service/target/account-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
```

Kiểm tra: `bash backend-core-banking/docker/e2e-p2.sh`. Dòng cuối phải là `OK: redelivered event did not open a second CASA`.

## Chạy E2E P3

Không cần service .NET: script tự gửi event KYC cho hai user demo `alice`, `bob` của realm `cbs`. Cần Kafka (`docker/docker-compose.yml` của thư mục cha), `docker/compose.yml` ở đây và bốn service Java:

```bash
java -jar payment-service/target/payment-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local   # 8084; ledger, party, account như ở P2
bash docker/e2e-p3.sh                                                                                 # dòng cuối: OK: P3 end to end
```

Chuyển ra ngoài (P4) cần thêm `rail-simulator` (8085, không cần profile): `bash docker/e2e-p4.sh`, khoảng 75 giây, dòng cuối `OK: P4 end to end`; chạy sau `e2e-p3.sh` để `alice` đã có tài khoản. Hành vi chọn bằng đầu số tài khoản nhận: `FAIL…` bị từ chối, `LATE…` im lặng rồi mới có kết quả khi hỏi lại, `LOST…` mất request đầu, `TWICE…` callback hai lần, còn lại thành công.

Nếu Keycloak `cbs` đã chạy từ trước P4, phải tạo lại để nạp scope mới: `docker compose -f docker/compose.yml up -d --force-recreate keycloak`.

## Chạy EOD

`POST /eod/{ngày}/run` ở cổng 8086, token `client_credentials` của client `eod-operator` (scope `eod:run`). `200` là ngày đó đã xong, kể cả từ lần chạy trước. `409` là dừng có lý do (`errorCode`); sửa nguyên nhân rồi gọi lại đúng ngày đó. Chưa có lịch tự chạy lúc 22:00. Kiểm tra: `bash docker/e2e-p5.sh` (cần `ledger`, `payment`, `eod-recon-service`; chạy sau `e2e-p3.sh`). Script đóng mọi ngày sổ đến hôm nay, không mở lại được; dòng cuối `OK: P5 end to end`.

Keycloak `cbs` tạo từ trước P5 phải tạo lại để có client mới (lệnh ở mục P3).

## EOD: các quyết định chính

- **Ledger giữ vòng đời ngày sổ** (`OPEN → CLOSING → CLOSED`), `eod-recon-service` chỉ ra lệnh qua API (scope `ledger:eod`). Self-check, snapshot và `CLOSED` commit cùng nhau, nên một ngày `CLOSED` luôn có snapshot đã qua kiểm tra.
- **Khách vẫn giao dịch khi chốt ngày.** Chỉ khoảnh khắc cut-off phải chờ các `post()` đang chạy. Self-check lỗi thì dừng lãi và các ngày sau, nhưng cut-off ngày sau vẫn chạy.
- **Kéo bút toán đã đóng băng qua API thay vì nghe Kafka** (khác 08): Ledger chỉ trả movement của ngày `CLOSED`, nên không có câu hỏi "đã nhận đủ event của ngày D chưa".
- **Lãi tính bằng số nguyên:** đơn vị = 1 VND × 1 ngày × 1 bps; 3.650.000 đơn vị = 1 VND. Phần lẻ mang sang, kể cả phần lẻ của lần nhập lãi.
- **Chạy lại không ghi hai lần:** `transaction_id` suy từ ngày + tài khoản + bước; lãi suất và ngày kế tiếp đóng băng ở lần chạy đầu.
- **Tiền vào sau cut-off** (booking D+1, value D) được tính bù ở run D+1, gộp vào cùng bút toán lãi (khác 04: entry riêng); phần bù ghi ở `accrual_runs.back_value_units`.
- **E7 có `value_date` là ngày sau kỳ lãi**, để lãi vừa nhập không bị tính bù cho ngày đã sinh ra nó.
- **Một run tại một thời điểm** bằng session advisory lock: process chết thì khoá tự nhả, không có trạng thái `RUNNING` phải gỡ tay.

## Chạy đối soát

Tất cả ở cổng 8086. User của realm `cbs`, client `ops-console`, mật khẩu = tên: `olga` (đề xuất), `oscar` (duyệt), `otto` (cả hai vai, để thử tự duyệt).

| Bước | API | Token |
|---|---|---|
| Nộp sao kê (`source` = `rail-simulator`) | `POST /recon/statements` | `eod-operator` (`recon:statement`) |
| Xem khoản lệch / đề xuất đang chờ | `GET /recon/breaks`, `GET /recon/approvals` | `ops-console` |
| Đề xuất trả tiền cho ai, hoặc đóng khoản lệch | `POST /recon/breaks/{id}/proposals` | `recon:propose` |
| Duyệt / từ chối | `POST /recon/approvals/{id}/approve`, `/reject` | `recon:approve` |

Kiểm tra: `bash docker/e2e-p6.sh` (cần `ledger`, `payment`, `rail-simulator`, `eod-recon-service`; chạy sau `e2e-p3.sh`), dòng cuối `OK: P6 end to end`.

`rail-simulator` có `GET /statement-lines`: những gì rail thật sự đã chi, dùng làm phía độc lập cho chiều ra. Keycloak `cbs` tạo từ trước P6 phải tạo lại (lệnh ở mục P3).

## Đối soát: các quyết định chính

- **Không bao giờ sửa sổ cho khớp.** Bút toán tự động duy nhất: tiền về không có lệnh → treo `2901` (E9), và đảo khoản treo đó nếu lệnh đến muộn. Mọi loại lệch khác chỉ được ghi lại cho người xử lý.
- **Lệch 1 VND là lệch.** Lệnh chưa có trên sao kê chỉ thành lệch sau 1 ngày (giả định T+1); lệnh Payment đang tự xử lý thì chờ.
- **Kéo lệnh từ Payment qua API thay vì read model Kafka** (khác 04): event chỉ có lệnh đã xong, còn đối soát cần cả lệnh đang treo; event đến trễ sẽ bị hiểu nhầm là "không có lệnh" và treo tiền sai.
- **Ledger là lớp chặn cuối:** treo / giải treo / đảo treo là `SUSPENSE_PARK` / `_SETTLE` / `_REVERSE` với `order_ref = recon-break:<id>`, nên quy tắc SETTLE ⊕ REVERSE sẵn có không cho vừa trả khách vừa rút lại, hay trả hai lần.
- **Bốn mắt ở ba lớp:** Keycloak chỉ cấp scope `recon:approve` cho người có role; code so `sub` của token; `CHECK (checker <> maker)` ở DB. Đề xuất không sửa được sau khi tạo (`eod_svc` không có quyền).
- **Trước khi duyệt, hỏi lại Payment.** Lệnh đã đến thì từ chối giải treo. Nếu lệnh đến sau khi đã trả, đối soát báo `PAID_TWICE`: phát hiện được, không ngăn được.
- **E10 mang `value_date` của ngày tiền về**, nên khách được tính cả lãi những ngày tiền bị treo.
- **Bút toán `INTEREST_*` và `SUSPENSE_*` cần scope `ledger:eod`**, để `payment-service` không đi vòng qua bước duyệt.

## Outbound saga: các quyết định chính

- **Im lặng không bao giờ dẫn tới hoàn tiền.** Chỉ `SUCCESS` hoặc `FAILED` tường minh mới kết thúc lệnh. Hoàn tiền khi rail đã chi là mất tiền thật; hoàn chậm chỉ là trải nghiệm kém.
- **Dòng order chính là hàng đợi gửi rail** (`next_rail_at`), thay cho dòng outbox trong 03: vẫn cùng transaction với `IN_CLEARING`, bớt một bảng phải giữ khớp.
- **Lần đầu gửi, các lần sau hỏi.** Lượt được ghi vào DB trước khi gọi rail, nên service chết giữa chừng cũng không gửi mù lần hai. Chỉ khi rail trả 404 mới gửi lại, với cùng end-to-end id.
- **Kết quả ghi sổ đầu tiên thắng.** Ledger chặn SETTLE ⊕ REVERSE; kết quả ngược đến sau chỉ được ghi vào `recon_break` + log ERROR để người xử lý.
- **E5 do Ledger tự dựng** từ bút toán gốc (`POST /ledger/entries/{id}/reversals` kèm `orderRef`); endpoint ghi sổ thường từ chối mọi `*_REVERSE`.
- **Prefund NAPAS** là một counter cùng cơ chế với hạn mức khách.

## Payment: các quyết định chính

- **Một lệnh, một `transaction_id`:** UUIDv5 từ id của order. Tài khoản, số tiền, phí, ngày giá trị được đóng băng lúc tạo order, nên mọi lần gửi lại đều giống hệt nhau.
- **Không rõ kết quả thì không đoán:** Ledger timeout hoặc trả mã lạ → `503 OUTCOME_UNKNOWN`, order giữ `VALIDATED`, job recovery gửi lại cùng `transaction_id`. Chỉ `INSUFFICIENT_FUNDS` và `REJECTED` được coi là từ chối.
- **Lease theo order (20 giây):** tại một thời điểm chỉ có một lời gọi Ledger cho mỗi order; request trùng nhận `409` + `Retry-After`. Nếu không có lease, một lần gọi có thể bị từ chối trong khi lần kia ghi sổ thành công.
- **Không có bảng `idempotency_keys` riêng** (khác 03): order đã có `UNIQUE(client_id, idempotency_key)` + `request_hash`, và response suy ra hoàn toàn từ order ở trạng thái cuối.
- **Hạn mức** giữ bằng conditional update cùng transaction với `RECEIVED → VALIDATED`; trả lại cùng transaction với `REJECTED`, đúng kỳ ghi trên order.
- **Chủ tài khoản** kiểm từ read model dựng bằng event; tài khoản của người khác và tài khoản không tồn tại cùng trả `404`.
- **`created_by` trong sổ** lấy từ `azp` của token, không từ body.

## Module

| Module | Vai trò |
|---|---|
| `pom.xml` (parent) | Kế thừa `spring-boot-starter-parent`; `dependencyManagement` + `pluginManagement`; Java 25 |
| `platform/money` | `Money` (BIGINT minor units) + `Currency` |
| `platform/test-support` | Testcontainers PostgreSQL dùng chung cho test |
| `platform/messaging` | Outbox + relay, dedupe consumer (`processed_messages`), dead-letter, log retry |
| `party-service` (8081) | ACL với .NET: `iam.user-registered` + `kyc.approved` → `KycTier`, phát `party.kyc-tier-changed` |
| `account-service` (8082) | Mở CASA `PENDING → ACTIVE` qua Ledger, phát `account.opened` |
| `platform/service-auth` | Token `client_credentials` cho lời gọi service → service |
| `payment-service` (8084) | `POST /payments`, `POST /payments/outbound`, `GET /payments/{id}`, `POST /rail/credits`, `POST /rail/callbacks`; phát `payment.completed`, `payment.reversed` |
| `rail-simulator` (8085) | Giả lập NAPAS / ngân hàng bên kia; trạng thái trong bộ nhớ |
| `eod-recon-service` (8086) | `POST /eod/{ngày}/run`: đóng ngày, tính và nhập lãi; `/recon/**`: đối soát và duyệt |
| `system-tests` | Test đầu-cuối trên jar thật, chạy ở pha `verify` |
| `ledger-service` (8083) | Spring Boot (Virtual Threads), Liquibase DDL, jOOQ codegen bằng Testcontainers, domain/application/adapter/infrastructure |
| `docker/` | `compose.yml` (Postgres 18, 5 DB / 5 role; Keycloak realm `cbs`), `smoke.sh` |
| `.github/workflows/ci.yml` | CI chạy `./mvnw -B verify` |

## Kết quả HTTP của `POST /ledger/entries`

| Kết quả `post()` | HTTP |
|---|---|
| `Posted` | 201 |
| `Duplicate` (cùng `transactionId`, cùng payload) | 200, caller coi như `Posted` |
| `Conflict` (cùng `transactionId`, khác payload) | 409 problem+json |
| `InsufficientFunds` | 422 problem+json, `accountCode` |
| `Rejected` (validate, status account, SETTLE + REVERSE, đảo hai lần, đảo entry thuộc lệnh / entry reversal, overflow) | 422 problem+json |

`POST /ledger/entries` không nhận `reversesEntryId` (field bị bỏ qua); reversal E8 chỉ qua `POST /ledger/entries/{id}/reversals`. Bên trong, `post()` chỉ chấp nhận `reversesEntryId` khi các dòng là **mirror chính xác** của entry gốc, entry gốc không phải reversal, và nếu entry gốc có `order_ref` thì phải là bước `<X>_REVERSE` của đúng lệnh đó (01 E5) — nên bước 3 SETTLE ⊕ REVERSE luôn áp dụng.

## Bằng chứng (test)

191 test (money 9, test-support 1, messaging 3, service-auth 3, party-service 12, account-service 5, payment-service 43, rail-simulator 2, ledger-service 76, eod-recon-service 25, system-tests 12).

- `MoneyFlowIT` (system-tests, không có bản giả nào): retry song song, giết Ledger và Payment giữa chừng, rail im lặng / từ chối / mất request / callback hai lần. Sau mỗi test kiểm: tổng Nợ = tổng Có, `balances` = tổng posting, số dư `2301` = tổng lệnh đang chờ rail, không có `recon_break`. Thêm kịch bản EOD: Ledger chết ở lần chạy đầu, chạy lại trong lúc khách vẫn chuyển tiền, chạy lần hai không đổi gì.
- `EodRunIntegrationTest` (Postgres thật, Ledger giả): cho lỗi ở **từng** lời gọi Ledger, trước hoặc sau khi việc đã xong, chạy lại luôn ra cùng sổ; 3 seed, 3 tháng giao dịch ngẫu nhiên có back-value, tổng lãi khớp phép tính độc lập từng ngày.
- `ReconIntegrationTest` (Postgres thật, Ledger và Payment giả): từng loại lệch, lệnh đến muộn trước và sau khi giải treo, tự duyệt bị chặn ở code và ở DB, lỗi ở từng lời gọi Ledger rồi chạy lại vẫn ra cùng sổ. `MoneyFlowIT` chạy trọn luồng này với Keycloak thật.
- `BusinessDayTest`: đóng 10 ngày liên tiếp trong lúc 8 luồng ghi sổ; số dư bị sửa tay hoặc entry không có posting thì không đóng được ngày.
- `OutboundSagaIntegrationTest`: thêm callback mâu thuẫn, callback ngược chiều đồng thời, callback đến sớm, hết prefund.

- `PaymentApiIntegrationTest` (HTTP, JWT ký thật, Postgres, Kafka; Ledger là bản giả): 20 request song song cùng key chỉ trừ tiền một lần, mất response của Ledger, hạn mức khi chạy song song, BOLA, scope/audience.
- `CbsRealmTest`: import đúng `docker/keycloak/cbs-realm.json` vào Keycloak thật, kiểm scope và audience từng client.
- `LedgerSecurityTest`: token thiếu, hết hạn, sai audience, bị sửa → 401; sai scope → 403.

- `OutboxRelayTest`: đúng thứ tự, dừng ở lần gửi lỗi, chỉ một relay hoạt động mỗi database.
- `PartyOnboardingIntegrationTest`, `AccountOpeningIntegrationTest` (Postgres + Kafka thật): giao lại message, sai thứ tự, message hỏng, mất response của ledger; luôn chỉ một party / một CASA.
- `DotnetContractTest`: fixture do chính serializer Kafka của MassTransit 8.3.6 sinh ra.

- `PostingServiceTest`, `LedgerConcurrencyTest`: từng bước của `post()` (idempotency, lock order, re-check status / `allow_negative` sau khi giữ khoá, day gate, overflow). Test freeze / day gate poll `pg_stat_activity` (`wait_event_type = 'Lock'`) để chứng minh `post()` thực sự bị chặn trước khi nhả khoá.
- Test chạy app với role `ledger_svc` (như `application-local.yml`); Liquibase migrate bằng superuser của container. Setup đặc quyền (ghi raw journal, đổi `business_days`, freeze) dùng kết nối superuser riêng, tường minh.
- `LedgerInvariantsSeededTest`: property test bằng JUnit với 3 seed cố định (không dùng jqwik), 10.000 request/seed, 32 virtual-thread worker, Hikari pool 20. Kiểm: sum DR = sum CR, `balances` = sum postings, không overdraft (kể cả mọi `Posted.newAvailable` của CASA không âm, bắt overdraft thoáng qua), retry không sinh entry thứ hai. Đo: khoảng 25-32 giây/seed, cả class khoảng 100 giây.
- `LedgerSchemaMigrationTest`: append-only trigger, deferred balance trigger, `REVOKE` cho `ledger_svc`.
- `ReversalTest`: reversal entry; từ chối đảo entry thuộc lệnh ngoài (phải qua `OUTBOUND_REVERSE`), đảo một reversal, `reversesEntryId` không mirror / không tồn tại.
- `LedgerArchitectureTest` (ArchUnit): chỉ `..infrastructure.persistence..` được dùng package jOOQ sinh ra `com.cbpoc.ledger.infrastructure.persistence.jooq` (nguyên tắc D4). Đã chạy mutation probe: thêm một class ở `application` dùng `Tables.POSTINGS` thì rule đỏ, xoá thì xanh.

## Giới hạn đã biết

- Hot-account buckets tối thiểu (`bucket_count = 1`); `postings` chỉ có partition DEFAULT; chưa có holds / freeze API / maker-checker; ledger chưa phát event.
- Chưa có handler map `DataAccessException` / `IllegalStateException` sang 500/503 có problem+json; các lỗi này rơi về 500 mặc định của Spring.
- Đo hiệu năng chỉ trên Docker Compose một máy; không phải benchmark.
- EOD: chạy tay, chưa có lịch 22:00; chưa có sao kê, event `DayClosed`, cảnh báo clearing/suspense quá hạn, close-with-exception, báo cáo P&L. Lãi suất CASA là một con số cấu hình (0,10%/năm, giả định) vì chưa có Product Catalog. Bảng `holidays` chỉ có ngày lễ cố định của 2027; Tết, Giỗ Tổ và ngày nghỉ bù phải thêm tay.
- EOD tính lãi quét toàn bộ lịch sử movement của tài khoản mỗi ngày và ghi từng bút toán một: đủ cho POC, không đủ cho hàng triệu tài khoản.
- Đối soát: sao kê nhận dạng JSON riêng, chưa đọc MT940/camt.053; một rail duy nhất; chưa so số dư `1101`/`1102` với số dư cuối trên sao kê (safeguarding), chưa có chỉ số tuổi khoản treo, chưa trả lại tiền cho người gửi. Metric `recon.breaks` chưa có nơi thu thập. Mỗi nguồn chỉ nhận một sao kê mỗi ngày; sao kê sửa lại bị từ chối.
- API đọc của `party-service`, `account-service` chưa có auth (chỉ nghe `127.0.0.1`); chưa có mTLS; secret trong realm `cbs` chỉ dùng cho dev.
- Hai user demo của realm `cbs` tách rời user của `iam-service`: IAM chưa tạo user trong Keycloak, nên người đăng ký qua IAM chưa có token để chuyển tiền.
- Đảo bút toán nghiệp vụ (E8) qua Ledger chỉ cần scope `ledger:post`, chưa qua hai người duyệt; chỉ giải treo suspense mới có.
- Payment: chưa có điểm cắm Fraud/AML, circuit breaker, Product Catalog (phí là cấu hình). `recon_break` của Payment chỉ là cờ; khoản lệch tương ứng do đối soát tìm ra từ sao kê; chưa có metric tuổi lệnh đang chờ, chỉ có log ERROR sau 15 phút. INBOUND vào tài khoản không tồn tại trả 422, tiền được treo suspense khi đối soát.
- Một request tới Ledger bị kẹt trên mạng lâu hơn lease rồi mới đến vẫn có thể ghi sổ sau khi order đã bị từ chối; Payment ghi log ERROR nếu thấy lệch, còn lại do đối soát.
- Chưa truyền `traceparent` qua Kafka; chưa dọn `outbox` / `processed_messages`.
- `iam-service`: gửi event trước khi lưu DB (có thể có event ma); chưa nhận `kyc.approved` nên trạng thái user không tự thành `Active`; integration test đỏ sẵn (test chạy ngoài `Development` nên Keycloak HTTP bị từ chối).
- `kyc-service`: duyệt bằng endpoint dev vì sanctions screening luôn ném lỗi, không API nào gọi bước duyệt, OCR/liveness cần Azure; restore mới cần `NuGetAudit=false` do package có lỗ hổng.
- MFE chưa chạy được luồng KYC (lệch hợp đồng API, token sau đăng ký không dùng được cho KYC).
- Đảo một entry không tồn tại trả 422 `REJECTED`, chưa phải 404.
- `LedgerExceptionHandler` map mọi `IllegalArgumentException` sang 400 — quá rộng, có thể che bug nội bộ thành lỗi input.
- Changeset 001 tạo role `ledger_svc` LOGIN với mật khẩu dev (`ledger_svc`) — chỉ dùng cho dev/test; môi trường thật phải lấy credential từ secrets manager.
- `request_hash` phụ thuộc thứ tự dòng: cùng nội dung nhưng đổi thứ tự dòng bị coi là `Conflict`.
- Hết số lần retry day gate (không có ngày OPEN) trả 500 thường; đúng ra phải là 503 + `Retry-After`.
