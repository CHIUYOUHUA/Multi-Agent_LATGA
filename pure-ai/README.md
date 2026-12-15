# 純 AI 版本（對照組）

不經過 LATGA：把 Swagger 和 ODG 上傳到 LLM 網頁版，只下一次 prompt，直接拿回 Karate 腳本，不驗證、不修復。

## 輸入

- `Nagerswagger.json`（Nager.Date API V3 的 Swagger）
- `odg.json`（RestTestGen 產生的操作相依圖）

## Prompt

```
根據這兩個檔案利用等價劃分和邊界值或是等價劃分和列舉的方式直接生成karate測試腳本給我腳本藥可以直接使用
```

## 輸出

`nager.feature`：LLM 網頁版產生的腳本，原樣保存。

## 比較結果（2026-12-06，latga-comparator 對真的 Nager.Date 執行）

| 版本 | 測試列數 | 通過 | 腳本寫錯 | 找到的 API 問題 | 有違規值的參數 |
|---|---|---|---|---|---|
| 純 AI | 47 | 43 | 0 | 4 | 3/11 |
| 學長原版（v1-llm-pipeline） | 82 | 26 | 56 | 0 | — |
| 初階（v2-exec-feedback） | 53 | 41 | 4 | 8 | 11/11 |
| CMC（v3-simple-repair） | 48 | 45 | 2 | 1 | 11/11 |
| 現在（v4-dual-line-mbcc） | 45 | 32 | 0 | 13 | 11/11 |

純 AI 的腳本有檢查回應內容（其他版本只檢查狀態碼），但很多列的斷言寫成「200 或 204 或 400 都算通過」，
所以有 4 列送了 Swagger 不允許的值、API 照樣接受，腳本也算通過。
