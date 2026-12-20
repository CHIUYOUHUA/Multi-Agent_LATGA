# 精簡方法 F 新版：BCC＋參數間的依賴＋三級分級

2026-11-27 實作完成（程式沒有 commit）。舊版方法 F 保留在桌面的 `LATGA-main(1) cmc - 方法F舊版`。

## 一、和舊版的差別

| | 舊版方法 F | 新版 |
|---|---|---|
| 精簡在哪裡 | Karate 跑完、修復完之後，把列合併成 ECC | **B 線找到參數時**就只產生代表的組合（BCC＋依賴），合併時直接用 |
| 交給使用者的腳本 | 合併後的 ECC 列 | 不合併：每列只和基準列差一個值 |
| 負向列 | 分三組合併 | 一列只放一個錯誤 |
| 參數之間的依賴 | 沒有處理 | 找出大小關係，多測「相等」和「反過來大一格」 |
| 案例等級 | 沒有 | 重要、中等、次要三級，用 Karate 標籤區分 |
| 合併版 | 就是主腳本 | 選用的 `_quick.feature`（`latga.quickcheck.enabled=true`） |

## 二、流程

1. **找參數類別**：規則表做等價劃分加邊界值，沒有邊界的做等價劃分加列舉（`ParamCandidateFinder`）。
2. **找參數依賴**（`ParamDependencies`）：
   - ① 說明文字：欄位、物件、操作的說明裡提到同一層的另一個欄位，用整字比對。再用中英文句型表判斷方向和能不能相等，例如「不能大於」是 ≤、「必須晚於」是 <、「must not be less than」是 ≥。
   - ② 命名規則：同一層、型別都是數字或日期，名稱只差在 start/end、min/max、minimum/maximum、from/to、begin/finish。
   - ③ Agent（B 線開 Agent 時才用，`DependencyAgent`，prompt 在 `prompts/agentprompt/agent1_dependency.txt`）：用 `a <= b` 的寫法提出依賴，程式再檢查欄位存在、在同一層、型別可以比較，才收下。
   - 這一版只處理大小關係（Relational）。欄位說明提到另一個欄位的 enum 值時（例如「status 是 completed 時才能填」），
     記成 Requires 候選，寫進指標檔的 `bLine.dependencyCandidates`，不產生測試列。
   - 找到的依賴、來源和驗證結果寫在腳本 `Feature:` 下面的註解（`# 參數依賴：`）和指標檔的 `bLine.dependencies`。
3. **產生正向列**（`ParamHttpVerifier`，預設 MBCC＋依賴；`latga.combination=bcc` 只用一個基準列，`pairwise` 是對照組）：
   - 基準列：每個參數都用正常值。有依賴時，大的一邊設成「小的一邊加一格」。
   - Pairwise：任兩個參數的合法值組合都至少出現一次（`Combinations`）。違反依賴就調整另一個欄位（`ParamDependencies.adjust`），
     還是不能成立就把那兩個欄位換回基準值。參數表裡組合沒涵蓋的正向列（Agent 想的值、路徑參數）照 BCC 補送，每個值至少測一次。
   - 組合列被拒絕就拆開：一次只留一個和基準列不同的值重送。單獨也被拒絕的值記成找到的問題，這一列把它換回基準值再送一次；
     每個值單獨都成功，就是組合的問題，整列留下。同一個值單獨送過就不再送。
   - BCC：一次只換一個值，被拒絕時一樣拆開重送。
   - 調整後還是不能成立的正向列（例如開始日是 9999-12-31），不送出，記在 unresolved。
4. **依賴關係列**：從基準列各送兩列，A=B 和 A 比 B 大一格。

   | 依賴的來源 | A=B 的預期 | A 比 B 大一格的預期 | API 結果和預期不同時 |
   |---|---|---|---|
   | ① 說明寫了 `<` | 拒絕（4xx） | 拒絕 | 記成疑似 API 錯誤，斷言不改 |
   | ① 說明寫了 `≤` | 接受 | 拒絕 | 記成疑似 API 錯誤，斷言不改 |
   | ② 命名，或 ③ Agent | 只檢查非 5xx | 拒絕；API 沒擋就改成只檢查非 5xx（未證實） | 不當成錯誤 |

5. **送真實請求驗證**：負向列一列一個錯誤，其他值用基準列。
6. **合併成腳本、Karate 執行、修復**：照原本的流程。斷言照規格，不照實際回應改。
   最後一次執行完，比對每個 Outline 失敗的列和通過的列，列出可疑的值（`FailureSuspects`，印在畫面和指標檔的 `failureSuspects`）。
7. **分級**（`CaseLevels`，存檔前做）：每個 Outline 依等級拆成加標籤的 Examples 區塊，重要的排最前面。

## 三、三級分法（由上往下判斷，符合第一條就停）

**重要＝回歸測試（`@regression`）：** 程式每改一次就重跑，確認原本會動的還會動、修好的錯沒有再出現。
因為很常跑，所以同一件事只留一列。新的錯靠完整測試（中等、次要）去找。

**MBCC 有兩組基準列（2026-12-20 起）：** 每一列先找出它是從哪一組基準換出來的（和哪一組差最少個值，一樣少時算第一組），
再和那一組比。第一組基準列進回歸集；第二組也是正常路徑，但進回歸集只是重複確認，所以放中等最前面。
基準列的數目是我們自己訂的預設（`latga.mbcc.bases=2`，可以調），沒有論文規定要幾組。

| # | 條件 | 等級 | 標籤 |
|---|---|---|---|
| 1 | 最後一次執行回 5xx、預期拒絕卻成功、預期接受卻被拒絕（已經找到的問題） | 重要 | `@important @regression @known-issue` |
| 1 | 同上，但是第二組基準換出來的，而且第一組換同樣的值時回一樣的狀態碼（同一個問題） | 中等 | `@medium @known-issue` |
| 2 | 端點沒有確認過的基準列；或基準列的成功回應是快取給的（有 `Age` 標頭）而且帶查詢參數 | 次要 | `@minor @unconfirmed` |
| 3 | 依賴列：已經確認，或說明有寫 | 重要 | `@important @regression` |
| 3 | 依賴列：只靠命名或 Agent，API 也沒擋（未證實） | 次要 | `@minor` |
| 4 | 第一組基準列（DELETE 的「先建立再刪除」也算） | 重要 | `@important @regression` |
| 4 | 第二組基準列 | 中等，排在中等最前面 | `@medium` |
| 5 | 單一參數的邊界值 | 中等 | `@medium` |
| 6 | 必填缺失、資源不存在 | 中等 | `@medium` |
| 7 | 正向的組合列（兩個以上的值和自己的基準列不同） | 中等 | `@medium` |
| 8 | 其他合法類別、異常值、body 形狀 | 次要 | `@minor` |
| — | 跨服務測試（微服務版，`ServiceDependencyGraph`） | 重要 | `@important @regression @cross-service` |

**同一個等級裡的順序：** 第二組基準列最前面，接著第一組換出來的列，再來第二組換出來的列；每一組裡邊界值在前。

**例子（選課系統 `GET /api/students`，第一組基準 2, 20, CS, 2；第二組 1, 50, EE, 1）：**

| page, size, department, grade | 說明 | 等級 |
|---|---|---|
| 2, 20, CS, 2 | 第一組基準列 | 重要 |
| 1, 50, EE, 1 | 第二組基準列 | 中等（最前面） |
| 0, 20, CS, 2 | 第一組，page 邊界值 | 中等 |
| 2, 20, CS, 5 | 第一組，grade 邊界值 | 中等 |
| 1, 50, EE, 5 | 第二組，grade 邊界值 | 中等（排在第一組後面） |
| 2, 20, notInEnumValue, 2 | 第一組，異常值 | 次要 |
| 1, 50, notInEnumValue, 1 | 第二組，異常值 | 次要 |

這個例子用 12-10 產生的 `students.feature` 拿掉標籤、照新規則重新分級確認過（2026-12-20）。

**用法：**

| 目的 | 指令 |
|---|---|
| 回歸測試，只跑重要的 | `--tags @regression` |
| 回歸測試，先不跑已經知道的問題 | `--tags @regression --tags ~@known-issue`（兩個 `--tags` 是「而且」） |
| 跑完之後找失敗的原因（比對失敗列和通過列） | `java -cp <LATGA 的 classpath> Karate.tools.FailureSuspects target/karate-reports` |
| 排除基準列沒確認的端點 | `--tags ~@unconfirmed` |
| 全部都跑 | 不加標籤；每個 Outline 裡重要的會先跑 |

**開關：** `latga.levels.enabled=false` 可以關掉分級，給實驗比較「原本順序」用。

## 四、每一步的論文依據

以下是兩個研究 session 用 Crossref 核對過的資料。結論標「依摘要」「依記憶」的，**都沒有讀過全文**，引用前請核對。

| 步驟 | 論文 | 支持什麼 |
|---|---|---|
| BCC、ECC 的定義 | Ammann, P., & Offutt, J. (1994). Using formal methods to derive test frames in category-partition testing. COMPASS '94. 10.1109/CMPASS.1994.318466 | BCC 的出處（依記憶） |
| BCC 比 ECC 好 | Grindal, M., Lindström, B., Offutt, J., & Andler, S. F. (2006). An evaluation of combination strategies for test case selection. Empirical Software Engineering. 10.1007/s10664-006-9024-2 | ECC 抓錯最少，BCC 接近兩兩組合（依摘要） |
| 依賴很常見，大多只牽涉兩個參數 | Martin-Lopez, A., Segura, S., & Ruiz-Cortés, A. (2019). A Catalogue of Inter-parameter Dependencies in RESTful Web APIs. ICSOC 2019. 10.1007/978-3-030-33702-5_31 | 85% 的 API 有依賴，86% 只牽涉兩個參數；分成 7 類；大小關係常常只隱含在名稱裡（依全文） |
| ① 說明文字提到另一個欄位 | Grent, H., Akimov, A., & Aniche, M. (2021). Automatically Identifying Parameter Constraints in Complex Web APIs: A Case Study at Adyen. ICSE-SEIP 2021. 10.1109/ICSE-SEIP52600.2021.00016 | 文件分析沒有誤報，漏掉的主要原因是文件沒寫（依全文） |
| ① 句型判斷方向 | Wu, H., Xu, L., Niu, X., & Nie, C. (2022). Combinatorial testing of RESTful APIs. ICSE 2022. 10.1145/3510003.3510151 | 用句型從說明文字抽限制（依全文） |
| ① 也掃物件和操作的說明 | Kim, M., Corradini, D., Sinha, S., Orso, A., Pasqua, M., Tzoref-Brill, R., & Ceccato, M. (2023). Enhancing REST API Testing with NLP Techniques. ISSTA 2023. 10.1145/3597926.3598131 | 抽限制後再用請求驗證（依摘要，全文沒讀到） |
| ③ LLM 讀規格 | Kim, M., Stennett, T., Shah, D., Sinha, S., & Orso, A. (2024). Leveraging Large Language Models to Improve REST API Testing. ICSE-NIER 2024. 10.1145/3639476.3639769 | LLM 從說明抽限制（依全文） |
| ③ LLM 找依賴 | Le, T., et al. (2024). KAT: Dependency-Aware Automated API Testing with Large Language Models. ICST 2024. 10.1109/ICST60714.2024.00017 | 依部分全文 |
| ③ 的寫法和檢查 | Martin-Lopez, A., Segura, S., Müller, C., & Ruiz-Cortés, A. (2022). Specification and Automated Analysis of Inter-Parameter Dependencies in Web APIs. IEEE TSC. 10.1109/TSC.2021.3050610 | IDL 的大小關係寫法（依全文預印本） |
| 違反依賴不能回 2xx | Martin-Lopez, A., Segura, S., & Ruiz-Cortés, A. (2020). RESTest: Black-Box Constraint-Based Testing of RESTful Web APIs. ICSOC 2020. 10.1007/978-3-030-65310-1_33 | 依全文 |
| A=B 和大一格是關係的邊界 | White, L. J., & Cohen, E. I. (1980). A domain strategy for computer program testing. IEEE TSE. 10.1109/TSE.1980.234486 | 邊界上的 ON 點、邊界外的 OFF 點（依記憶） |
| 不能成立的組合要排除 | Cohen, M. B., Dwyer, M. B., & Shi, J. (2008). Constructing interaction test suites for highly-configurable systems in the presence of constraints: A greedy approach. IEEE TSE. 10.1109/TSE.2008.50 | 依記憶 |
| 負向列一列一個錯誤 | Ostrand, T. J., & Balcer, M. J. (1988). The category-partition method for specifying and generating functional tests. CACM. | [error] 選項只放進一個測試（依記憶） |
| 分級的整體架構 | Felderer, M., & Schieferdecker, I. (2014). A taxonomy of risk-based testing. STTT. 10.1007/s10009-014-0332-3 | 依摘要 |
| 不看程式碼也能排序 | Henard, C., Papadakis, M., Harman, M., Jia, Y., & Le Traon, Y. (2016). Comparing white-box and black-box test prioritization. ICSE '16. 10.1145/2884781.2884791 | 黑箱和白箱的抓錯速率最多差 4%（依摘要） |
| 基準列重要 | Haidry, S.-e-Z., & Miller, T. (2013). Using dependency structures for prioritization of functional test suites. IEEE TSE. 10.1109/TSE.2012.26 | 依摘要 |
| 找到問題的列重要 | Kim, J.-M., & Porter, A. (2002). A history-based test prioritization technique for regression testing in resource constrained environments. ICSE 2002. 10.1109/ICSE.2002.1007961 | 依摘要 |
| 邊界值排在前面 | Reid, S. C. (1997). An empirical analysis of equivalence partitioning, boundary value analysis and random testing. METRICS 1997. 10.1109/METRIC.1997.637166 | 邊界值分析最有效，等價劃分和隨機測試都不到它的一半（依摘要） |
| 必填缺失、404 是錯誤情境 | Corradini, D., et al. (2022). Automated black-box testing of nominal and error scenarios in RESTful APIs. STVR. 10.1002/stvr.1808 | 依摘要 |
| 未確認的不放進回歸集 | Luo, Q., Hariri, F., Eloussi, L., & Marinov, D. (2014). An empirical analysis of flaky tests. FSE 2014. 10.1145/2635868.2635920 | 依記憶，間接支持 |
| 評估指標 APFD | Rothermel, G., Untch, R. H., Chu, C., & Harrold, M. J. (2001). Prioritizing test cases for regression testing. IEEE TSE. 10.1109/32.962562 | 依摘要 |

**沒有論文直接支持的部分（要在論文裡寫成 LATGA 自己的做法）：**
- ② 命名規則：只有 Martin-Lopez 2019 和 Grent 2021 間接支持。
- 中文句型表、整字比對。
- 分級第 1 條的「預期接受卻被拒絕」：研究 session 的版本沒有這一條，我加進去，因為它和其他已經找到的問題一樣需要每次重跑。

## 五、實測結果（不呼叫 LLM，只跑 B 線）

選課系統（`course-selection-demo`）：

| 版本 | 找到的依賴 | 結果 |
|---|---|---|
| 正確版本 | 5 組：課程新增、修改的日期和節次各 2 組，查詢的學分上下限 1 組 | 全部「已確認」；A=B 的預期都和 API 一致 |
| 開 F07、F15 | 同上 | F07（結束日早於開始日被接受）記成「規格有寫但 API 沒擋」；F15（同一天回 500）記成 API 錯誤 |

- **購物車：** 沒有找到任何依賴，沒有誤報。
- **修好兩個原本就有的問題之後，**選課系統「合法卻被拒絕」的列從 45 個降到 4 個：
  - 日期正常值原本用今天，現在固定為 2020-06-15。
  - 9999-12-31 加一天會變成不合法的日期，現在不會再產生。
- **剩下的 4 個**是生日範圍只寫在說明裡，屬於 Swagger 本身沒寫齊。

選課系統新增了 F15～F17（說明在 `course-selection-demo/FAULTS.md`，不能給 LATGA），三個一起開，只跑 B 線的實測：

| 方法（開關） | 送出的請求 | F15 同一天回 500 | F16 4 學分＋200 人回 500 | F17 1 學分＋學費 20000 回 422 |
|---|---|---|---|---|
| 只有 BCC（`dependencies.enabled=false`） | 738 | 抓不到 | 抓不到 | 抓不到 |
| **BCC＋依賴（新版 F，預設）** | 614 | **抓到** | 抓不到 | 抓不到 |
| 全部欄位 Pairwise（`combination=pairwise`） | 550 | **抓到**（依賴列） | **抓到** | **抓到** |
| 全部組合（`combination=all`） | 584 | **抓到**（依賴列） | 新增課程超過 50 組，改用 BCC | 同左 |

**注意：上表的「送出的請求」是產生腳本時 B 線送的請求，不是腳本的列數，也沒有用「同一份腳本去跑有錯誤的版本」。**
所以 2026-11-27 又做了一次比較公平的實驗（下面那張表），上表只當參考。

### 公平比較：正確版本產生一次，同一批列拿去跑每一個錯誤版本

做法：
1. 每種方法都在**正確版本**的選課系統產生測試列（不呼叫 LLM，只跑 B 線）。
2. 同一批列，每次只開一個錯誤（F01～F17，F13 要跨端點流程，不測），重新啟動 API 再送一次。
3. 某一列在正確版本通過、在錯誤版本不通過，就算「抓到」。DELETE 列不重送（會刪掉種子資料，影響後面的列）。

工具在 scratchpad（`bsmoke/FaultMatrix.java`、`run_matrix.ps1`、`analyze.py`），還沒放進專案；之後的 APFD 工具可以用同一個做法。

| | 只有 BCC | **BCC＋依賴** | 只有 Pairwise | **Pairwise＋依賴** | 全部組合＋依賴 |
|---|---|---|---|---|---|
| 腳本列數 | 424 | 432 | 403 | 424 | 426 |
| 在正確版本會通過的列 | 379 | 374 | **320** | 365 | 360 |
| 抓到的錯誤（16 個） | 11 | 12 | 11 | **14** | 12 |
| F15 同一天回 500 | 抓不到 | 抓到 | 抓不到 | 抓到 | 抓到 |
| F16 4 學分＋200 人 | 抓不到 | 抓不到 | 抓不到 | **抓到** | 抓不到 |
| F17 1 學分＋學費 20000 | 抓不到 | 抓不到 | 抓不到 | **抓到** | 抓不到 |

- 五種方法都抓不到 F05（學號開頭）和 F10（address 是 null）：規則表沒有產生這兩種值，和組合方法無關。
- F01～F15 這 14 個「單一參數或依賴」的錯誤，BCC＋依賴和 Pairwise＋依賴抓到的一樣多（都是 12 個）；差別只在 F16、F17。
- 「全部組合」在新增、修改課程超過 50 組，改用 BCC，所以結果和 BCC＋依賴一樣。
- 購物車的列數也差不多：BCC 254 列、Pairwise 249 列（正向列 97 和 100）。

**只有 Pairwise（沒有依賴）為什麼抓不到 F16、F17：** 含有「4 學分＋200 人」的那一列，日期剛好組成開始日＝結束日＝9999-12-31，
在正確版本就被拒絕（400），所以這一列在任何版本都不會通過，F16 被它遮住。Pairwise 一列同時換好幾個值，
只要其中一個值或一組關係不合法，整列的其他組合都等於沒測。依賴調整把日期改回合法，同一列就抓得到。
所以 **Pairwise 比 BCC 更需要依賴調整**。

**這個結果的限制：**
- F16、F17 是為了比較精簡方法特地設計成「兩個參數的組合」才出錯，對 Pairwise 有利。F01～F15 沒有這個偏向，兩者打平。
- 只有一個 API 有埋錯誤。
- Pairwise 的列一次換好幾個值，失敗時看不出是哪個值造成的；現在分級把這種列放「次要」，所以抓到 F16、F17 的列不在 `@regression` 裡（見分級的選項）。

- 只有 BCC 送的請求反而最多：沒有依賴調整時，違反關係的列被拒絕，驗證器要拆開重送。
- Pairwise 這次的請求比較少，但每列同時換好幾個值，失敗時看不出是哪個值造成的，分級時都放「次要」。
- F17 原本設計成「學費 0」，但學費的預設值就是 0，基準列剛好用到，BCC 也抓得到，所以改成學費上限 20000。

### 用 LLM 跑完整流程（2026-11-27，選課系統正確版本，BCC＋依賴）

| | Agent 全關（application.properties 現在的設定） | Agent 全開（launch.json 的 C5-all-no-min） |
|---|---|---|
| 總時間 | 2 分 32 秒 | 12 分 8 秒 |
| 腳本列數 | 433 | 471 |
| Karate 全部跑 | 414 通過、19 失敗 | 449 通過、22 失敗 |
| 找到的依賴 | 5 組，全部已確認 | 5 組，全部已確認；Agent 問了 6 個端點，沒有提出新的 |
| 分級（重要／中等／次要／未確認） | 69／241／107／16 | 73／244／138／16 |
| 只跑 `--tags @regression` | | 73 列（全部的 15%），56 通過、17 失敗 |

- 失敗的列都是之前就知道的問題，和新的精簡方法無關：選課重複回 409（資料狀態）、修改選課回 422（Swagger 沒寫）、生日 9999-12-31 被拒絕。
- `@regression` 的 17 個失敗就是這些「已經找到的問題」（分級第 1 條放重要）。所以回歸測試在 API 修好之前一定是紅的，見分級的選項。
- 輸出：`output/karate/Course_Selection_Demo_API_20261127_103911.feature`（Agent 全開）、
  `output/karate/Course_Selection_Demo_API_20261127_102608_無Agent.feature`；指標 `output/metrics/run_1fd8a051.json`、`run_52252899.json`。

### 產生腳本時送出的請求（2026-11-28，按用途分類）

| 請求用途 | BCC＋依賴 | Pairwise＋依賴 |
|---|---|---|
| 負向列（一列一個錯誤） | 238 | 238 |
| 正向列 | 165 | 125 |
| 新增後刪除、修改後還原 | 95 | 83 |
| 找基準列、依賴驗證、DELETE 等 | 116 | 112 |
| 合計 | 614 | 558 |

- 差別只在正向列：Pairwise 一列換好幾個值，涵蓋同樣的值需要的列比較少；而且現在被拒絕時不拆開，省掉了找原因的請求。
- 腳本列數差不多（432 對 424），因為大約 6 成是負向列，兩種方法一樣。
- 埋的 16 個錯誤：單一參數 12 個（F01–F06、F08–F12、F14），兩種方法都抓到 10 個（都漏 F05、F10，因為產生器沒有產生這兩種值）；
  有依賴的 2 個（F07、F15）都抓到；兩個無關參數的組合 2 個（F16、F17）只有 Pairwise＋依賴抓到。
- 組合列失敗時，比對「失敗的列都有、通過的列都沒有的值」可以找到原因：F08 的 8 列都有 `grade=4`，F09 的 10 列都有 `fee=20000`；
  F16 沒有單一可疑值，代表是兩個值的組合。

### 照決定改完程式後重跑（2026-11-28）

改了兩件事：組合列被拒絕要拆開重送；參數表裡組合沒涵蓋的正向列照 BCC 補送。

| | BCC＋依賴 | 只有 Pairwise | **Pairwise＋依賴** |
|---|---|---|---|
| 抓到幾個錯誤（共 16 個） | 12 | 13（改之前 11） | **14** |
| 腳本列數 | 432 | 436（403） | 448（424） |
| 在正確版本通過的列 | 374 | 391（320） | 399（365） |
| 產生時送的請求 | 614 | 861（541） | 716（558） |

- **只有 Pairwise 也抓到 F16、F17 了：** 被拒絕的組合列拆開後，把不合法的值換回基準值再送一次，原本被遮住的組合又測得到。
  但它還是漏 F15（開始和結束同一天），因為那要靠依賴列。
- **請求變多，比 BCC＋依賴多 102 次，原因有兩個：**
  - 拆開重送大約 70 次（含清理）：這是找原因要付的成本。
  - 補送大約 60 次：改之前 Pairwise **少測了這些列**，所以之前的請求數比較少是不公平的。少測的是：
    - 選填欄位不帶
    - 整段 body 的形狀
    - 路徑上不存在的 id
    - 日期下邊界
- **報告比對（`FailureSuspects`）用 Pairwise＋依賴的重送結果試：**
  - F08、F09、F01：找到單一值 `grade=4`、`fee=20000`、`credits=5`。
  - F16：新增課程找到 `credits=4＋capacity=200`；修改課程列出 3 組候選，正確的那組在裡面。
  - F17：新增課程列出 2 組候選，正確的 `credits=1＋fee=20000` 在裡面；修改課程只有 1 列失敗，找不到，要拆開重送。

### 程式審查後修的 4 個問題（2026-11-29）

| 問題 | 改法 |
|---|---|
| 修復回圈退回上一版時，執行紀錄沒有一起退回，分級和失敗列比對用到被丟掉那一版的結果 | 退回時和迴圈結束時，執行紀錄都換成留下來那一版的 |
| 判斷「組合沒涵蓋、要補送」看的是排好的組合，不是實際送出的列 | 改成記下實際留在腳本裡的值：被接受的組合列、單獨重送被拒絕的值 |
| 時間到時，組合列拆到一半、已經找到被拒絕的值，剩下沒試的值被當成沒問題，整列消失 | 記進 unresolved，寫出被拒絕的值和還沒試的值；沒試的值不算測到，後面照 BCC 補送 |
| 失敗列比對把失敗列裡獨有的值全部列成原因 | 出現 2 列以上的先報；只出現 1 列的，那一列只有它是獨有的才報；好幾個都只出現一次就說看不出是哪一個 |

重跑公平比較：抓到的錯誤不變（BCC＋依賴 12、只有 Pairwise 13、Pairwise＋依賴 14）。Pairwise＋依賴少 2 列（448 → 446）、請求少 4 次（716 → 712）。
少的 2 列是新增和修改課程「開始日 1969-12-31」的補送列：這個值已經在 4 列被接受的組合列裡（依賴調整後才出現），舊的判斷看調整前的組合，認不出來，所以重複補送。
失敗列比對用 11-28 LLM 完整流程的報告重跑：「Update enrollment」從 8 個可疑值剩 2 個（`status=enrolled` 7 列、`status=dropped` 1 列），「PUT course」從 4 個剩 1 個（`capacity=1` 8 列）。

### 用 LLM 跑完整流程（2026-11-28，Pairwise＋依賴，Agent 全開）

| | 11-27（BCC＋依賴） | 11-28（Pairwise＋依賴） |
|---|---|---|
| 總時間 | 12 分 8 秒 | 8 分 9 秒 |
| 腳本列數 | 471 | 525 |
| LATGA 最後一次執行 | 449 通過、22 失敗 | 506 通過、19 失敗（7 個是資料狀態） |
| 找到的依賴 | 5 組，全部已確認 | 5 組，全部已確認；Agent 問了 6 個端點，沒有提出新的 |
| 分級（重要／已知問題／中等／次要／未確認） | 73（含已知問題）／－／244／138／16 | 50／19／340／100／16 |
| `--tags @regression` | 73 列，17 失敗 | 69 列，19 失敗（都是已知問題） |
| `--tags @regression --tags ~@known-issue` | | **50 列，全部通過** |

- 中等從 244 變 340：Pairwise 的組合列從次要改成中等。
- B 線產生時送了 1025 次請求，包含 Agent 和合併前的所有驗證。
- 輸出：`output/karate/Course_Selection_Demo_API_20261128_041729.feature`，指標 `output/metrics/run_b13d04a7.json`。
- 另外用 Karate 單獨跑同一份腳本：525 列，502 通過、23 失敗。比 LATGA 自己跑時多 4 個失敗，都是選課的資料狀態。
  再用 `FailureSuspects` 讀 `karate-reports`：
  - 找到生日 `9999-12-31` 和 `interests` 5 個值被拒絕，這兩個是已知的問題。
  - 修改課程的 `capacity=1` 有 8 列都失敗。比較可能的原因是課程已經有人選，上限不能改成比已選人數少，屬於資料狀態。
- 限制：通過的列很少時（例如修改選課只有 1 列通過），每個只出現一次的值都會被列成可疑值，沒有參考價值。

## 已決定（2026-11-28，已經照這些改程式）

| 問題 | 決定 |
|---|---|
| 組合方法 | 兩種都留，預設改成 Pairwise（依賴一樣開著），BCC 留著當對照。**2026-11-30 改回：方法用 BCC＋依賴，預設 BCC，Pairwise 留著當對照組** |
| 組合列失敗時找原因 | 兩種都做：產生腳本時被拒絕的組合列拆開重送；跑完測試的報告比對失敗列和通過列，列出可疑的值 |
| 邊界值 | 先放中等，APFD 實驗後再決定 |
| Pairwise 組合列 | 有兩個以上的值和基準列不同 → 中等；其他照原規則 |
| 已經找到問題的列 | 留在重要，另外加 `@known-issue`，可以用 `--tags ~@known-issue` 排除 |
| 注入字串、異常值 | 次要（不變） |
| 只靠命名或 Agent 找到、API 沒擋的依賴列 | 次要（不變） |
| 缺必填、資源不存在 | 中等（不變） |
| 基準列沒確認的端點 | 全部 `@minor @unconfirmed`（不變） |
| 回歸集 | 只有重要（不變） |

## 六、要你決定的選項

| # | 選項 | 我的建議 | 優點 | 缺點 |
|---|---|---|---|---|
| 1 | 邊界值放「中等」最前面，或放「重要」 | 先放中等，用 APFD 決定 | 回歸集比較小 | Reid 1997 說邊界值最有效，放中等可能比較晚抓到錯 |
| 2 | 異常值（注入字串）放「次要」 | 放次要 | 回歸集比較小 | 注入字串可能和安全有關，這一條依據最弱 |
| 3 | APFD 實驗只做選課系統，或購物車也埋錯誤 | 先只做選課系統 | 不用改購物車 | 結論只來自一個 API；Andrews 2005 說人工埋的錯誤比真實錯誤難抓 |
| 4 | ② 命名規則的精確率、召回率要不要用 Martin-Lopez 的 IDEA 資料集量 | 要，但要先下載（Zenodo 10.5281/zenodo.4495135，1 MB xlsx） | 比只用兩個 API 有說服力 | 資料集可能沒有每個欄位的型別，精確率可能量不出來 |
| 5 | 依賴擴大到其他種類（Requires、OnlyOne 等） | 先不要，寫成限制 | 範圍可控 | Requires 佔所有依賴 35%，這一版找不到 |
| 6 | 快速檢查版 `_quick.feature` 留不留 | 留著，預設關閉 | 部署前快速檢查可以用 | 和 `@regression` 標籤的用途有點重疊 |
| 7 | Pairwise 對照組要不要也做依賴列 | 要（現在的做法） | 違反依賴的組合會被調整，不會浪費請求 | 和 BCC＋依賴比的時候，差別只剩正向列的組合方式；要比「純 Pairwise」就另外關掉依賴 |

## 七、實驗開關

| 開關 | 預設 | 用途 |
|---|---|---|
| `latga.combination` | `mbcc` | 多個基準列（`latga.mbcc.bases`，預設 2），各自一次換一個值，正向列和負向列都套（MBCC：Offutt & Alluri 2014；BCC：Ammann & Offutt 1994）；`bcc`：一個基準列，一次只換一個值；`pairwise`：全部欄位兩兩組合（IPOG 式貪婪演算法，Lei et al. 2007，對照組）；`all`：全部組合，超過 50 組的端點改用 BCC |
| `latga.dependencies.enabled` | `true` | `false`：不找參數依賴，就是「只有 BCC」組 |
| `latga.levels.enabled` | `true` | `false`：不分級，給 APFD 實驗的「原本順序」 |
| `latga.quickcheck.enabled` | `false` | 另外輸出 `_quick.feature` |

舊版方法 F（BCC 後合併成 ECC）用 `LATGA-main(1) cmc - 方法F舊版`（launch.json 的 `F-old`）。

## 八、還沒做的

- 依賴研究建議 ③ Agent 也讀 B 線的 4xx 錯誤訊息；現在 Agent 在送請求之前就提出依賴，還讀不到錯誤訊息。

- APFD 計算工具：要先在正確版本產生腳本，再每次只開一個錯誤各跑一次，記錄每一列抓到哪個錯誤。
- 沒有用 LLM 跑完整流程，也沒有用比較工具（latga-comparator）評分。比較工具可能要更新：它可能假設每個 Outline 只有一個 Examples 區塊。
- 程式沒有 commit。
