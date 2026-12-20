# LATGA

這是一個運用大型語言模型與使用者行為腳本，自動化生成Web API的黑箱測試案例。

LATGA方法包含兩種測試流程：

Structural Blackbox : 結合 LLM 與操作相依圖，自動產生涵蓋多種測試場景的 Karate 測試案例。

Behavioral Blackbox : 進一步透過 LLM 模擬前端互動流程，生成 Gherkin 行為腳本，再轉化為貼近實際操作行為的測試案例。

# 版本

每個版本有一個 Git 標籤，可以用 `git checkout <標籤>` 切換（由新到舊，main 是最新的 v5）。標籤名稱在 2026-12-13 改成方法的名字，舊標籤 `v1-handover`、`v2-early`、`v3-cmc`、`v4-current`、`v5-microservice` 已刪除，指到的 commit 不變：

| 標籤 | 名稱 | 說明 |
|---|---|---|
| `v5-microservice-sdg` | 微服務黑箱測試 | 在雙線組合覆蓋上加入微服務測試：多份 Swagger（gateway＋每個服務）、從 gateway／各服務／兩種都送、服務相依圖（SDG，使用者提供；沒有時可以用頁面上的「AI 生成 SDG」讀專案程式產生）產生跨服務測試、錯誤定位（gateway 還是哪個服務）；前端 `/micro` 頁面；選課系統微服務版在 `demo/course-selection-micro`。說明在 `docs/微服務測試.md`。選課系統微服務版目前**沒有埋錯誤**（候選清單在 `docs/微服務錯誤候選清單.md`，討論後再埋）。main 的最新版本就是這一版 |
| `v4-dual-line-mbcc` | 雙線組合覆蓋（原：現在的版本） | A 線（LLM 腳本骨架）與 B 線（參數表）並行；B 線用 MBCC＋參數依賴產生參數（`latga.combination=bcc` 可切回 BCC）並送真實請求驗證；Karate 引擎執行與修復；案例分級（`@important`、`@medium`、`@minor`）。說明在 `docs/` |
| `v3-simple-repair` | 精簡修復（原：CMC 論文的版本） | 單一流程：LLM 產生腳本、LLM 修復、自寫的 HTTP 探測 |
| `v2-exec-feedback` | 執行回饋修復（原：初階版本） | 加上程式修復與語法偵錯、LLM 修復、HTTP 探測、Swagger 完整度檢查與互動修復、等價劃分策略；修改 prompt 和前端 |
| `v1-llm-pipeline` | LLM 管線生成（原：學長原版） | 原版：LLM 產生 Karate 腳本，用 Maven 另外執行 Karate 驗證 |

# 環境需求

Spring Boot

Karate

# API Key

Key 不放在程式裡。`src/main/resources/application.properties` 從環境變數讀取：

```powershell
$env:OPENAI_API_KEY = "你的 OpenAI key"
$env:ANTHROPIC_API_KEY = "你的 Anthropic key"   # 用 Claude 時才需要
```

設定後再啟動 LATGA（`Start.LATGAexecutor`）。
