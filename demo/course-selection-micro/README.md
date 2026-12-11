# 選課系統微服務版

單體版選課系統（`course-selection-demo`）拆成三個服務加一個 gateway，給 LATGA 的微服務測試用。
**17 個埋入的錯誤全部移除**；規則、初始資料、回應格式和單體版一樣。資料存在記憶體，**重新啟動就回到初始狀態**。

## 啟動

```bash
../../mvnw -o -f pom.xml package -DskipTests
java -jar target/course-selection-micro-1.0.0.jar
```

| 服務 | port | 路徑 | 會呼叫 |
|---|---|---|---|
| gateway | 9100 | 全部 `/api/**`，依路徑轉送 | 學生、課程、選課服務 |
| 學生服務 | 9101 | `/api/students/**` | 選課服務（刪除學生前查有沒有修課中的課） |
| 課程服務 | 9102 | `/api/courses`、`/api/courses/{courseId}` | 選課服務（已選人數、刪除課程前檢查、刪除後清掉紀錄） |
| 選課服務 | 9103 | `/api/courses/{courseId}/enrollments/**` | 課程服務、學生服務、通知服務 |
| 通知服務 | 9104 | `/api/notifications` | 無。假裝是系統外的寄信平台（對外呼叫） |

- 每個服務是獨立的 Spring 應用程式，自己的 port、自己的資料，服務之間只用 HTTP 呼叫。
- 預設在同一個 JVM 全部啟動。要單獨停掉某個服務時，分開啟動：
  `java -jar target/course-selection-micro-1.0.0.jar --services=students,courses,enrollments,gateway`，
  再另外開一個 `--services=notifier`。
- 內部端點 `/internal/**` 只給服務之間用，gateway 不轉送，也不在公開的 Swagger。
- 依賴的服務連不上回 503，逾時回 504。選課通知寄不出去不影響選課結果。

## Swagger 和 ODG

| 檔案 | 用途 |
|---|---|
| `swagger/gateway.json` | 從 gateway 測（server 9100），路徑和單體版一樣 |
| `swagger/students.json`、`courses.json`、`enrollments.json` | 直接測每個服務 |
| `swagger/gateway-odg.json` | 單體版 RestTestGen 產生的 ODG，路徑相同，可以直接用 |

執行中也可以從 `http://localhost:<port>/openapi.json` 取得。前端在 `http://localhost:9100/`。

## 和單體版一樣嗎

單體版的 MBCC 腳本（726 列）改送到 gateway：結果和單體版的正確版本完全一樣（都是同樣的 21 列失敗）。

## 埋入的錯誤

**目前沒有埋任何錯誤**，等討論後再埋。開關（`--faults=`）先保留；候選清單和試跑結果在 LATGA 的 `docs/微服務錯誤候選清單.md`，**不要給 LATGA**。
