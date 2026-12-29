# Architecture Decision Records

ADR 記錄已確立、會限制後續設計的決策。Domain 名稱與不變量以 [CONTEXT.md](../../CONTEXT.md) 為準。

## Workflow

1. 從 [0000-template.md](0000-template.md) 複製新檔，使用下一個四位數編號。
2. `Status` 從 `Proposed` 開始；合併代表 `Accepted`。
3. 決策被取代時不刪檔，改為 `Superseded by ADR-NNNN`。
4. ADR 記錄「為何與取捨」；Implementation 細節留在 code/tests。

## Index

| ADR | Status | Decision |
| --- | --- | --- |
| [0001](0001-provider-execution-module.md) | Superseded | 原多 provider/fallback 決策，由 ADR-0011 取代。 |
| [0002](0002-durable-webhook-ingestion.md) | Accepted | 以 Mongo receipt 與 bounded executor 提供可靠 webhook ingestion。 |
| [0003](0003-persisted-runtime-settings.md) | Accepted | 非敏感 runtime settings 採 versioned persistence 與 deployment fallback。 |
| [0004](0004-provider-attempt-usage-accounting.md) | Accepted | 使用每次 provider attempt 的 usage event 與 pricing snapshot。 |
| [0005](0005-line-intent-rendering-seam.md) | Accepted | 集中 LINE intent parsing、authorization 與 message rendering。 |
| [0006](0006-required-and-optional-dependencies.md) | Accepted | MongoDB 為必要依賴；MinIO/OCR/AI 能力可 disabled/degraded。 |
| [0007](0007-shared-translation-workflow.md) | Accepted | 文字與圖片共用單一 Translation Workflow。 |
| [0008](0008-effective-user-preferences.md) | Accepted | 以 immutable effective User Preferences 集中 precedence 與 validation。 |
| [0009](0009-explicit-image-translation-pipeline.md) | Superseded | 圖片 pipeline 使用 explicit request/result，移除 ThreadLocal state；Java 端 OCR 與覆寫渲染由 ADR-0017 取代。 |
| [0010](0010-model-aware-bounded-cache.md) | Accepted | 翻譯 cache 有界、model-aware，且只保存安全成功。 |
| [0011](0011-openrouter-single-provider-adapter.md) | Accepted | 只保留 OpenRouter Adapter，模型由 catalog 動態探索與選擇。 |
| [0012](0012-idempotent-translation-actions.md) | Accepted | 翻譯結果 actions 使用 opaque record reference、owner check 與 durable claim。 |
| [0013](0013-versioned-translation-style-presets.md) | Accepted | 翻譯風格採 allowlisted stable ID、版本化 prompt 與 request-scoped override。 |
| [0015](0015-versioned-translation-prompt-system.md) | Accepted | 文字、圖片、OCR 與語言偵測採獨立版本化模板；locale/script 約束與 cache identity 一致。 |
| [0014](0014-split-minio-internal-and-public-endpoints.md) | Accepted | MinIO 內部 S3 操作與外部 presigned URL 使用不同 endpoint。 |
| [0016](0016-proxied-translated-image-delivery.md) | Accepted | 翻譯圖片以受限 proxy 直接輸出；木雷短網址為管理員可切換 Adapter。 |
| [0017](0017-image-translation-through-the-image-translator-service.md) | Accepted | 圖片交給同容器的 image-translator 服務翻譯並回傳圖片；移除 Java 端 OCR 與覆寫管線；服務只在 liveness。 |
| [0018](0018-read-pictures-with-a-local-ocr-engine.md) | Accepted | 圖上的字改在服務內以 RapidOCR 讀取，Google Vision 留作可切換的備案；`/v1` 預設只跑 Mode A。 |
| [0019](0019-translate-pictures-with-free-model-providers.md) | Accepted | 圖片的規劃與判定改走免費的 OpenAI 相容供應商（Cloudflare Workers AI，Groq 備援）；Anthropic 可用設定切回。 |
