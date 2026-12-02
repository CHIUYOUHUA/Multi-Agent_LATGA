# prompts 資料夾

送給 LLM 的文字都放在這裡，包含 Agent 的 system message。
改這裡的檔案就會生效，不用重新編譯；每次呼叫都會重新讀檔。

| 資料夾 | 內容 |
|---|---|
| `agentprompt/` | 四隻 Agent 的 system message，每個位置一個檔案；`【可用工具】` 要和程式的 `@Tool` 一致，有測試檢查 |
| `karate/` | Karate 腳本生成、格式修復、執行後修復、參數 HTTP 修復、測試策略 |
| `interactive/` | 互動式問題與使用者回答後的強化 prompt |
| `swagger/` | Swagger 補強、修復、完整性檢查、Editor |
| `gherkin/` | Gherkin 生成（`default_prompt` 是 `gherkin_prompt` 讀不到時的備用） |
| `fewshot/` | Few-shot 範例組裝 |
| `shared/` | 多處共用的短字串（截略提示、「(無)」、必填/選填） |

## 檔案格式

- `{{名稱}}`：由程式帶入的值。名稱打錯或缺值會直接報錯，不會把空字串送給 LLM。
- `<<<part01>>>`：分段記號，這一行本身不會送出。程式會依條件和迴圈組合各段，
  所以同一個檔案的段落不一定全部送出、也可能送多次。
- 每段結尾會去掉一個換行，其他空白和換行都照原樣送出。
- `%%` 開頭的行：給人看的註解，程式讀檔時整行拿掉，不會送給 LLM（整份讀入的檔案也一樣）。
  每個檔案開頭都寫了：用途、什麼時候送（實驗 C0～C6 有沒有用到）、哪個程式讀它；
  每段上面一行 `%% ▼ 段落名：` 寫這段什麼條件送出、`{{名稱}}` 填的是哪個輸入的哪一部分。

## 不是用 PromptLibrary 讀的檔案

`karate/Structural_prompt.txt`、`karate/Behavioral_prompt.txt`、`gherkin/gherkin_prompt.txt`
是整份讀入，不支援分段記號，頭尾空白會被去掉。

`karate/operation_analysis_prompt.txt` 目前沒有程式使用。

## 腳本裡的值由誰負責

LLM 寫的是骨架，Examples 只放得進 `'<x>'` 寫法的值。null、純空白、引號、注入字串、缺少欄位、
物件形狀由程式在合併時另外產生（`ParamCandidateFinder`、`ObjectRules`、`TypedOutline`），
所以 prompt 裡要 LLM 不用寫這些值，不是不測。

沒有邊界的路徑參數（Swagger 只寫 string、沒有任何約束）用等價劃分和列舉，不測邊界值。

API 要認證時，key 也由程式處理：設定環境變數 `LATGA_API_KEY`，腳本執行時才讀取，不會寫進 `.feature`。

## 留在程式碼裡的文字

- Agent 的 prompt：`ParamAssistant`、`ParamAgent`、`ParamTools`。
- 程式會比對的標記（例如 `[使用者未回答`、`[選項:`）：搬走後改文字會讓比對失效。
- 給人看的文字：log、例外訊息、網頁、LLM 失敗時的備用問題與選項。
