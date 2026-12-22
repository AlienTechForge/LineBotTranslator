# LINE Bot Translator：Domain Context

> 狀態：Accepted（maintainer 於 2026-08-11 確認）。

本文件是程式碼、文件與後續 Issue 共用的 ubiquitous language。新功能應先使用這裡的詞彙；若產品語意改變，先更新本文件與對應 ADR，再修改 Implementation。

## 產品邊界

本系統接收 LINE webhook，把文字、圖片、命令或 postback 轉成明確 intent，執行翻譯或管理操作，再以 LINE message 回覆。MongoDB 是必要的 durable state；MinIO 與圖片翻譯服務可 disabled/degraded；OpenRouter 是唯一 AI Provider，其設定狀態直接影響翻譯 readiness。

目前產品範圍包含文字翻譯、指定目標語言、圖片翻譯（交給圖片翻譯服務、回傳翻好的圖片）、翻譯結果 actions、個人翻譯偏好、管理員卡片、runtime settings、使用量／成本報表與可靠 webhook ingestion。

下列項目明確不在目前範圍，不應從本文件推導為待實作功能：

- 個人資料匯出與刪除
- 語音翻譯與朗讀
- 翻譯評分與修正
- 成本／品質自動路由
- 使用者與群組 quota
- 語言學習模式
- 群組共享詞彙表
- Self-hosted local model Adapter
- LIFF 個人設定入口

## 核心 domain 名詞

| Canonical term | 定義 | 不代表 |
| --- | --- | --- |
| **LINE Interaction** | 一次 LINE 文字、圖片或 postback 輸入及其回覆。 | 不等同一次 AI 呼叫；language detection 與 translation 可各自執行一次 Provider Attempt。 |
| **LINE Intent** | `LineIntentParser` 從文字或 postback 產生的結構化意圖，例如一般翻譯、快速翻譯、使用者命令或管理員命令。 | 不是原始 LINE payload，也不是可任意執行的字串。 |
| **Admin Intent** | `AdminIntentParser` 驗證後的管理操作。敏感操作執行前必須重新授權。 | 不是「解析成功即已授權」。 |
| **Translation Request** | 已正規化、可進入共用 workflow 的翻譯需求；包含 User Profile、原文、可選目標語言、可選單次 style preset、request kind 與開始時間。 | 不是 provider-specific request body。 |
| **Translation Result** | 成功 workflow 的結果；包含來源／目標語言、實際 provider/model、實際 style/version、token metadata、latency 與翻譯文字。 | 不只是一段翻譯後字串。 |
| **Translation Action** | 從 Translation Result 建立的複製、換目標語言、換風格或重新翻譯操作；provider action 只攜帶 opaque Translation Record ID 與 allowlisted target/style，執行時重新驗證 owner 並先取得 durable claim。 | 不可把原文／譯文放進 postback data，也不代表重複點擊可重複計費。 |
| **Translation Style Preset** | 具有穩定 ID、本地化名稱與版本化 provider prompt rule 的 allowlisted 翻譯風格；目前包含 faithful、natural、casual、formal、business、subtitle。 | 不是可由使用者注入的任意 system prompt，也不是成本／品質路由。 |
| **Translation Workflow** | `TranslationWorkflowModule` 擁有的單次流程：Language Detection → resolve User Preferences → 選目標語言 → provider execution → 成功持久化。 | 不包含 LINE webhook 驗簽或 LINE message rendering。 |
| **Translation Request Kind** | 翻譯來源類型：一般文字、快速文字或圖片 OCR。 | 不等同 Usage Event 的 TEXT/IMAGE 維度。 |
| **Language Detection** | 判定 Translation Request 的 source language；可由規則與 AI detection 組合。 | 不決定 provider，也不直接寫入使用者偏好。 |
| **Source Language** | 原文被偵測出的語言。 | 不是使用者希望的輸出語言。 |
| **Target Language** | 本次 Translation Request 實際要輸出的語言；可由命令指定或由 User Preferences 推導。 | 不一定等於全域 fallback。 |
| **User Profile** | MongoDB 中的使用者 identity、LINE profile metadata、活動時間與翻譯計數。 | 不應被當成所有設定規則的 Interface。 |
| **User Preferences** | `UserPreferencesModule` 對外提供的 immutable effective preferences：target language、中文目標語言、OpenRouter model、預設 Translation Style Preset 與最近語言。 | 不包含 API keys，也不等同原始 `UserProfile` document。 |
| **Runtime Settings** | 管理員可動態變更、MongoDB versioned persistence 的非敏感全域設定；包含翻譯 defaults、圖片翻譯開關（`ocrEnabled`，部署預設 `OCR_ENABLED`）、木雷短網址輸出與圖片文字回覆開關（`imageTextReplyEnabled`，預設關），以及管理員 LINE user ID 清單（`ADMIN_USERS` 只是清單尚未保存時的 bootstrap seed）；讀取失敗時使用 deployment defaults。 | 不可保存 credential、token、API key 或 connection secret；管理員 user ID 是個人識別碼，日誌只能使用 `SafeLog.user(...)` 指紋。 |
| **AI Provider** | 應用程式直接串接的外部 AI gateway；目前且唯一為 OpenRouter。 | OpenRouter catalog 內的模型廠商不是應用程式的直接 provider。 |
| **Provider Adapter** | `AiProviderAdapter` Interface 的唯一 Implementation `OpenRouterService`，封裝 Chat Completions request/response/error。 | 不包含圖片翻譯服務（`services/image-translator`，它自己呼叫 Vision、Anthropic 與 OpenRouter），也不在 caller 暴露 wire payload。 |
| **AI Model Catalog** | `AiModelCatalog` 提供的 OpenRouter model/capability/pricing snapshot，具有 TTL cache 與 stale fallback。 | 不是寫死的模型 allowlist，也不包含非文字輸出模型。 |
| **Model Selection** | 依 User Preferences → Runtime Settings → deployment default 決定本次 OpenRouter model，並以 catalog 驗證 capability。 | 不是成本／品質自動路由，也不會跨 provider fallback。 |
| **Provider Attempt** | 對 OpenRouter 的一次實際 operation，具有 status、outcome、model 與 latency。 | 不等同整體 Translation Result；一次 workflow 可有 detection 與 translation 等不同 operation。 |
| **AI Execution Outcome** | provider execution Module 對 caller 的 normalized Success 或 Failure。 | Caller 不應解析第三方 exception message 決策。 |
| **Translation Cache** | 以內容 hash、target、provider/model、style、glossary 與 prompt version 建立 identity 的 bounded Caffeine cache。 | 不是產品「翻譯記憶」或永久歷史；failure 不會寫入。 |
| **Translation Record** | 成功 Translation Workflow 的 durable product record；包含原文、譯文、語言、實際 provider/model、實際 style/version、時間與圖片 storage metadata；圖片翻譯另帶服務回報的 mode（A/B）、tier、verdict、usability 與費用（`imageMode`、`imageTier`、`imageVerdict`、`imageUsability`、`imageCostUsd`）。 | 文字翻譯不可用來推算精確 token/cost；圖片費用是服務回報的估計值。 |
| **Image Translation** | LINE image download → validation → optional storage of the original → `ImageTranslatorClient` 呼叫圖片翻譯服務（`POST /v1/translations`，目標語言是使用者的偏好語言）→ 依服務的 `status`／`tier` 回覆翻譯後的圖片或文字，並保存 Translation Record。不經過共用 Translation Workflow，也沒有 Java 端的 OCR 或覆寫渲染。 | 圖片存檔失敗不等於圖片翻譯必須失敗；服務停擺不影響文字翻譯。 |
| **Image Storage Result** | MinIO storage 的 stored/not-stored 結果與可選 URL。 | 不可假設每張圖片都有 URL。 |
| **Translated Image Delivery** | 以 MinIO presigned URL 直接產生 LINE Image Message；預設只回這張圖（`tier: warned` 時圖片後多一則警語），`imageTextReplyEnabled` 開啟時再附辨識文字、譯文與 Translation Actions 的文字訊息；可選用木雷縮短，或配置 `/i/{token}` original/preview proxy。 | 不改變 Image Storage retention；短網址有效期不可長於 presigned URL。 |
| **Usage Event** | 每個 Provider Attempt 的 privacy-minimized accounting event，保存 operation、provider/model、status、latency、token、pricing snapshot 與 cost。 | 不保存 user ID、原文、譯文、correlation ID、provider payload 或 secret。 |
| **Pricing Snapshot** | Usage Event 發生時套用的 pricing version、effective date、currency 與 cost。 | 歷史報表不應用最新價格重算。 |
| **Usage Report** | MongoDB aggregation 產生的期間／provider／model／content kind 統計。 | 不應把全部 Translation Record 載入記憶體。 |
| **Webhook Receipt** | 以 `webhookEventId` 建立的 durable TTL processing receipt，保存 claim/status/attempt metadata。 | 不保存訊息內容或 reply token。 |
| **Webhook Claim** | worker 對 receipt 取得的處理租約，避免 redelivery 重複執行 business operation。 | 不代表 LINE 已收到 reply。 |

## 核心不變量

1. LINE webhook 必須先驗證 signature，才可建立 receipt 或處理 event。
2. 同一 `webhookEventId` 不可重複執行 business operation；queue 滿或 receipt store 暫時不可用時回 `503`，交由 LINE redelivery。
3. Controller 只是協定 Adapter：可以驗證 signature 或 bearer token、檢查傳送者來源、驗證 transport 參數並委派給 Module，再把 Module 結果轉成 HTTP／LINE 回應；intent grammar、business execution 與 message assembly 不回流 Controller。目前的 Adapter：
   - `LineWebhookIngestionController`：以 LINE SDK `WebhookParser` 驗證 `X-Line-Signature` 並解析 body，確認每個 event 都有合法的 event ID 與時間，才交給 `WebhookIngestionModule`；signature 或 body 無效回 `400`，event 被拒絕或 ingestion 不可用回 `503`；不解析 intent，也不傳送 reply（由 reply Adapter 負責）。
   - `LineBotController`：LINE SDK event 的 Adapter。傳送者沒有 `userId`（群組或聊天室成員未同意分享）時，只回 `LineMessageRenderer` 產生的引導訊息，不進入 parser、`LineInteractionModule` 或圖片 pipeline。文字與 postback 依序呼叫 `LineIntentParser`、`LineLoadingFeedback.beforeText` 與 `LineInteractionModule.execute`，回單一 LINE Message；圖片不經 parser，在 `LineLoadingFeedback.startImage` 的 loading session 內直接呼叫 `LineInteractionModule.executeImage`（無論成功或失敗都關閉 session），回有順序的 `List<Message>`。`LineControllerArchitectureContractTests` 以原始碼斷言它不含 command `switch`、`/` 前綴判斷、`TextMessage` 組裝或 `StringBuilder`。
   - `ImageProxyController`（ADR 0016）：`/i/{token}` 與 `/i/{token}/preview` 只檢查 token 格式並委派 `ImageProxyContentService`；格式錯誤或查無 asset 一律回通用 `404`，成功回應固定加上 `nosniff`、`no-referrer` 標頭，不暴露上游 URL。
   - `AdminImageGalleryController`：營運人員的 web 操作面，不經 LINE Admin Intent；只在 `ADMIN_WEB_TOKEN` 非空白時註冊，否則所有 route 都是 `404`。`AdminImageGalleryWebConfiguration` 的 interceptor 在解析參數前驗證 `Authorization: Bearer`（比對 SHA-256 digest，不接受 URL 中的 token，也不記錄 token）；除了不含資料的靜態頁 `/admin/images` 外，缺少或錯誤的 token 一律回 `401`。list、preview URL 與 delete 全部委派 `MinioObjectBrowser`，Controller 只做參數驗證與錯誤對應。
   - `TestController`：只在 `dev`／`test` profile 註冊的可用性診斷，production 不暴露（`ProductionEndpointIsolationTests`）。資料庫診斷只呼叫 `count()`；MinIO 診斷呼叫 `MinioStorageService.isAvailable()`，該方法同時探測復原，bucket 不存在時會建立 bucket。兩者都不寫入使用者資料、不上傳物件，也不回傳計數、識別碼或 signed URL（`DevelopmentDiagnosticSafetyTests`）。
4. Admin Intent 的授權必須發生在任何敏感 `AdminService` 呼叫前；每次 interaction 都重新檢查。
5. Translation Workflow 只消費 immutable effective User Preferences；其他 Module 不直接推測 `UserProfile` 欄位 fallback。
6. Provider caller 只依 normalized outcome 決策；成功結果與 Translation Record 必須使用 OpenRouter 實際回傳的 provider/model metadata，不可用 requested/default 值代替。
7. 只有成功 Translation Workflow 才建立 Translation Record 並增加成功翻譯計數；失敗不可留下假成功紀錄。
8. Translation Cache 只保存可安全重用的成功，且 key 與 metrics 只含原文的 SHA-256 digest，不含原文。目前有三種 cache，各自的寫入規則如下：
   - 文字翻譯（`CachedTranslationAdapter` 搭配 `CaffeineTranslationCacheStore`）：identity 為 `TranslationCacheKey`，由 source digest、target language、provider、model、Translation Style Preset ID、glossary version 與 prompt version 組成；prompt version 是 preset prompt version 加文字 prompt version（ADR 0013、ADR 0015）。寫入時以 provider 實際回傳的 model 當 key，並以規劃路由的 key 建索引，所以別名 model 讀得到實際版本。只有成功、未使用 fallback、provider 與規劃路由一致且通過 `TargetLocalePolicy.accepts` 的結果才寫入（該檢查要求譯文非空白，並只對 `zh-TW`／`zh-Hant`／`zh-CN`／`zh-Hans` 目標比對繁簡專用字，其他目標語言沒有 script 檢查）；`TranslationCacheSkipReason` 列出不寫入的情況：`FAILURE`（含被 `max_tokens` 截斷的 normalized failure）、`SAFETY_BLOCKED`、`FALLBACK`、`ROUTE_MISMATCH` 與 `INVALID_RESPONSE`。命中時以同一個驗證再檢查，不合格視為 miss。容量與時效有界：`TRANSLATION_CACHE_TTL`（expire-after-write）與 `TRANSLATION_CACHE_MAX_ENTRIES`。
   - 圖片 structured 翻譯：沒有獨立 store，`StructuredImageTranslationAdapter` 經 `CachedTranslationAdapter.translateValidated` 共用同一個 store 與 TTL／容量；source digest 取自送出的 region payload，prompt version 另加圖片 prompt version 與 structured schema version。只有通過嚴格驗證（schema、每個可翻譯 region 恰好一個答案、protected token 保留，以及同一個 `TargetLocalePolicy.accepts` 檢查，所以只有中文目標會驗證繁簡字集）的回應才寫入；未通過者，包含最後以部分 region 降級採用的回應，記為 `INVALID_RESPONSE` 而不寫入。
   - `LanguageDetectionCache`：只記住 AI 語言偵測的語言代碼，不是翻譯結果。key 只有文字的 SHA-256 digest（偵測 model、prompt 與預設中文變體在 process 內固定，不入 key）；它是獨立的 Caffeine 實例，但沿用 Translation Cache 的 TTL 與 maximum entries。`unknown`（偵測失敗）不寫入，下次會重新偵測；本地規則 fallback 的結果不經過這個 cache。命中時不再產生 detection Provider Attempt。
9. Image Translation pipeline 不在 singleton/thread field 保存 request state；MinIO 是 optional side effect，storage degraded 時仍可繼續翻譯。圖片翻譯服務（loopback、`X-Service-Token`）失敗不影響文字翻譯：它只在 liveness 群組（`imageTranslator`），不在 readiness。
10. MinIO 內部 S3 操作使用 `MINIO_ENDPOINT`；外部 presigned URL 由 `MINIO_PUBLIC_ENDPOINT` 獨立簽署，避免流量被迫繞過 reverse proxy。
11. Runtime Settings 只保存 allowlisted 非敏感欄位，具有 schema version、revision、operator 與 timestamp；Mongo 讀取失敗時回 deployment defaults。
12. 每個 Provider Attempt 產生一個 Usage Event；app 不做跨 provider fallback；accounting failure 採 fail-open，不可改變 provider outcome。
13. Usage Event 與 logs 遵守 data minimization；credential、使用者原文、辨識結果、服務令牌、signed URL 與第三方完整 payload 不得記錄。
14. AI Prompt 由 server-owned versioned catalog 產生；文字與圖片翻譯使用獨立模板。Target locale 以 BCP 47 canonical form 注入，圖片回應另驗證 locale/script，prompt/schema version 納入 cache identity。
15. Translation Action 必須以 `recordId + userId` 驗證 ownership；同一來源紀錄與 target 的 durable claim 在 lease 內只允許一次 Provider Attempt；超過 lease 仍為 processing 的 claim 只能由一個 worker 原子接手重試。每次取得 claim 遞增 `attempt` fencing token，完成狀態只能以 `_id + attempt + PROCESSING` 條件寫入，失去 lease 的舊 worker 不得覆寫接手者。
16. Translation Style 只接受 catalog 內的 stable ID；單次 style 不可修改使用者預設，無效或已移除的 stored style 回退 faithful。
17. Translated Image Delivery 只接受內部 pipeline 產生的 HTTPS `translated-images/` presigned URL；木雷 Adapter 必須驗證 AWS V4 query，不得縮短 caller 提供的任意 URL。

## 端到端流程

### 文字與命令

1. `LineWebhookIngestionController` 驗證 signature，交給 `WebhookIngestionModule` claim/dispatch。
2. `LineWebhookEventProcessor` 把 LINE SDK event 送到 `LineBotController` Adapter。
3. `LineIntentParser` 將一般文字、快速翻譯、命令或 postback 轉成 LINE Intent。
4. `LineInteractionModule` 執行 intent；一般翻譯進入 `TranslationService` 與 `TranslationWorkflowModule`，管理命令進入 `AdminInteractionModule`。
5. `LineMessageRenderer` 或 `AdminCardRenderer` 將結果轉成 LINE message。
6. reply Adapter 傳送結果；成功或 poison 狀態寫回 Webhook Receipt。reply token 過期（LINE 回 `Invalid reply token`）時，Adapter 改以 push 傳送同一則結果，受每日上限與 `LINE_PUSH_FALLBACK_ENABLED` 約束，因為 push 會消耗官方帳號每月訊息額度。

### Translation Workflow

1. 驗證 Translation Request。
2. 執行 Language Detection。
3. 由 `UserPreferencesModule` resolve effective preferences。
4. 以 explicit target language 或 preferences 決定 Target Language；以單次 preset 或 preferences 決定實際 Translation Style Preset。
5. `CachedTranslationAdapter` 以實際 style ID/version 查安全 cache identity；miss 時呼叫 `AiProviderExecutionModule`。
6. provider execution 經 Model Selection 選出一個 OpenRouter model，執行單一 Provider Attempt 並寫 Usage Event。
7. 成功時建立 Translation Result、Translation Record，更新 User Profile 活動與最近語言；LINE renderer 可用 record ID 建立安全 Translation Actions；失敗回 normalized failure。

### Image Translation

1. 從 LINE blob API 下載圖片並驗證（類型、大小、尺寸、像素；EXIF 轉正）；失敗回明確 failure stage。
2. 嘗試 MinIO storage 存下原圖；失敗只產生 not-stored result。
3. 目標語言是使用者 profile 的偏好語言（與文字翻譯同一個 `UserPreferences` 解析，`/外文翻譯` 設定生效）。`ImageTranslatorClient` 以 multipart `POST /v1/translations`（`image`、`target_lang`、`request_id` = LINE message id，標頭 `X-Service-Token`）呼叫同容器內的圖片翻譯服務（`IMAGE_TRANSLATOR_URL`，預設 `http://127.0.0.1:4041`；讀取逾時 `IMAGE_TRANSLATOR_TIMEOUT`，預設 `PT4M`）。LINE 重送同一則事件時服務回 409，機器人回通用失敗、不會再翻一次。
4. 依服務的 `status` 回覆：`image` 取回 PNG（`GET <image.path>`），超過 `IMAGE_TRANSLATION_MAX_OUTPUT_BYTES` 或 `IMAGE_TRANSLATION_DELIVERY_TARGET_BYTES` 時改成 JPEG，再存成 translated image 並回 LINE Image Message，`tier: warned` 時圖片後多一則警語；`text_only` 回「圖片無法完整翻譯，以下是文字翻譯：」加譯文；`no_text` 回未能識別文字；`error` 的 `anthropic_budget`／`openrouter_budget` 回額度已用完，其他原因回通用失敗；HTTP 錯誤、逾時或無法解析的回應回「圖片翻譯服務暫時無法使用」。圖片取不回、太大或存不進 storage 時，只要服務給了譯文就改回文字。
5. 有圖或有譯文時保存 Translation Record（`sourceText` 是服務辨識的全文、`translatedText` 是服務整理的譯文，加上 image URL/storage state 與 `imageMode`、`imageTier`、`imageVerdict`、`imageUsability`、`imageCostUsd`），並更新 User Profile 的活動與最近語言；資料庫寫入失敗只會讓這則回覆沒有 Translation Actions，不會讓回覆失敗。管理員 `/admin stats` 顯示本月圖片翻譯費用的估計。
6. 有安全 generated artifact 時直接回 LINE Image Message；木雷開關啟用時縮短 presigned URL。若額外配置 proxy public base，優先用 original/preview proxy URL。`imageTextReplyEnabled`（預設關，管理員可開）啟用時，圖片（與警語）之後再附一則辨識文字、譯文與 Translation Actions（不重複長網址）；Quick Reply 只出現在最後一則。

### 管理員互動

1. raw command 經 `AdminIntentParser` 產生 Admin Intent 並完成參數驗證。
2. `AdminInteractionModule` 先呼叫 `isAdmin`；未授權立即回 access-denied card。
3. 已授權才執行 stats、broadcast、user、settings 或 usage operation。
4. 所有結果由 `AdminCardRenderer` 產生 Flex card，必要時安全降級為截斷純文字。

## Module 與 Seam

| Module | Interface / input | Implementation responsibility | Depth / Leverage / Locality |
| --- | --- | --- | --- |
| Webhook ingestion | `WebhookIngestionModule.ingest(Event)` | claim、bounded dispatch、poison、reply retry | 將可靠性集中在單一 Seam，所有 LINE event 共用。 |
| LINE interaction | `LineIntent` / `AdminIntent` | parse、validate、authorize、execute、render | Controller 保持淺薄 Adapter；新增互動不擴張 Controller switch。 |
| Translation workflow | `TranslationWorkflowRequest` → `TranslationWorkflowOutcome` | detection、preferences、target、execution、persistence | 文字與圖片共用不變量，避免兩條流程漂移。 |
| User preferences | `UserPreferencesModule` → `UserPreferences` | precedence、validation、persistence、recent languages | 外部只看 immutable Interface，fallback Locality 留在 Module。 |
| Provider execution | `AiProviderAdapter`、`AiExecutionOutcome` | model validation、normalized errors、actual metadata、usage attempt | OpenRouter wire 差異留在唯一 Adapter Implementation。 |
| AI model catalog | `AiModelCatalog` → `AiModelPage` | discovery、capability/pricing parsing、TTL/stale cache、bounded search | 模型變動集中在 catalog Seam；LINE 與 admin 不直接呼叫 provider API。 |
| Runtime settings | `RuntimeSettingsSource` → `RuntimeSettings` | allowlist、versioned persistence、fallback、audit metadata | admin 與 consumers 共用一個 non-secret Seam。 |
| Usage accounting | `AiUsageEventSink`、`UsageQuery` | attempt event、pricing snapshot、Mongo aggregation | accounting fail-open；report 不依賴 Translation Record 掃描。 |
| Image translation | `ImageTranslationRequest` → `ImageTranslationOutcome` | download、validation、storage、service call（`ImageTranslatorClient`）、delivery、record | request state 為 explicit value，optional storage failure 局部化；服務的失敗對應到各自的 failure stage 與回覆。 |
| Translated image delivery | `ImageTranslationReply` → LINE `ImageMessage`、警語與文字訊息 | direct signed URL、optional proxy/preview、optional 木雷 Adapter | 木雷 failure 回退 presigned URL，不影響翻譯。 |
| Admin image gallery | `AdminImageGalleryController` → `MinioObjectBrowser` | `ADMIN_WEB_TOKEN` bearer 驗證、僅限 `images/` 與 `translated-images/` 的 list／preview／delete | 使用者原圖不自動刪除，營運人員由此頁手動清理；token 未設定時不註冊任何路由。 |

## Durable data ownership

| Collection | Owner | 可保存 | 不可保存／不可假設 |
| --- | --- | --- | --- |
| `user_profiles` | User Preferences / profile services | LINE profile metadata、preferences、活動與計數 | API secrets；其他 Module 不直接重建 preference precedence。 |
| `translation_records` | Translation Workflow | 成功翻譯內容、語言、actual provider/model、actual style/version、時間、image storage metadata、圖片翻譯服務的 mode/tier/verdict/usability/cost | 文字翻譯的精確 token/cost；失敗 attempt。 |
| `translation_action_claims` | Translation Action Module | hashed action ID、owner、來源／結果 record ID、target、style ID、status、`attempt`、timestamps | 原文、譯文、LINE payload、postback data、provider payload 或 secret。 |
| `runtime_settings` | Runtime Settings Module | allowlisted settings、schema/revision、operator/time | credential、token、API key、connection secret。 |
| `ai_usage_events` | Usage Accounting Module | provider attempt metadata、token、pricing/cost snapshot | user ID、原文、譯文、correlation ID、secret。 |
| `daily_usage` | `DailyUsageLimits` | 台灣時間當日、文字或圖片、使用者或群組 ID、累計費用（micro USD），兩天後由 TTL 刪除 | 原文、譯文、模型、單次用量。 |
| `webhook_event_receipts` | Webhook ingestion | event ID、status、claim/attempt/time metadata | LINE message content、reply token。 |

## Maintainer 確認清單

- [x] 「User Profile」只代表 identity/activity document；effective 設定統稱「User Preferences」。
- [x] 管理員可動態變更的全域非敏感設定統稱「Runtime Settings」。
- [x] 「Translation Record」是含內容的產品歷史；「Usage Event」是無個資的 provider-attempt accounting，兩者不可互換。
- [x] 「Model Selection」只代表 preference/default precedence 與 capability validation；不代表成本／品質自動路由或跨 provider fallback。
- [x] 上列九項排除功能仍不在目前產品範圍。

本清單已由 maintainer 確認；未來語意變更以 ADR 記錄。
