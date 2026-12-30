# ADR-0019: Translate pictures with free model providers

- Date: 2026-12-30

## Status

Accepted

## Context

圖片翻譯的規劃（分組與翻譯）和成品判定都呼叫 Anthropic API。擁有者決定圖片翻譯完全不花錢；帳戶沒有額度時，每張圖都以「圖片處理失敗」收場。原本的程式還會把同一個被拒絕的請求用三種形式各送一次，日誌只留下例外的類別名，看不出真正原因。

圖片多半是手機截圖，含私人對話，所以供應商不能拿內容訓練模型。

## Decision

- `IMAGE_LLM_PROVIDERS` 決定模型呼叫走哪裡：`anthropic`（程式的預設，行為不變），或免費供應商的清單，依序嘗試。部署的預設是 `cloudflare,groq`。
- 接點只有 `claude_units.create_message`：規劃、Mode C 翻譯與 judge 都從這裡出去。`app/free_llm.py` 把同一份 Anthropic 請求改寫成 OpenAI 相容格式，再把回應包回原本的形狀，呼叫端、prompt 與 JSON schema 共用一份。
- 主要供應商是 Cloudflare Workers AI 的 `@cf/google/gemma-4-26b-a4b-it`，關閉推理；備援是 Groq 的 `qwen/qwen3.8-27b`。沒有金鑰的供應商直接略過，所以備援可以之後再補。
- 400、401、402、403 不重送；408、429、5xx 與連線失敗只重試一次，還有下一個供應商時不久等。
- 免費模型的費用記 0，本月 Anthropic 預算用完也不擋這條路。
- Anthropic 路徑遇到 400 時，只有錯誤訊息在講 fallback 或 beta 參數才換下一種形式，其他 400 立即回報。
- 上游的 HTTP 狀態與錯誤訊息欄位寫進日誌：遮掉金鑰、最多 300 字，不含請求內容。

## Consequences

### Positive

- 圖片翻譯沒有費用。切回 Anthropic 只要改一個 Actions Variable 並重新部署。
- 供應商拒絕請求時，日誌直接寫出原因。

### Negative / trade-offs

- 免費額度有上限：Workers AI 每天 10,000 Neurons（台灣時間 08:00 重置），實測一張截圖約 65–110，等於一天約 90–150 張。超過就回錯誤，不會扣款，但前提是帳戶維持 Workers Free；升級到付費方案後超額會計費。
- 比較慢，而且隨供應商的負載變動：實測一張圖約 15–90 秒。
- Groq 免費方案每分鐘輸入 7,000、輸出 1,000 tokens，單次要求超過就會被拒絕，所以輸出上限設為 1,000。實測 7 段文字的公告用掉 761 個輸出 tokens，估計約 9 段是上限；字多的圖（例如 44 行的菜單）放不下，Cloudflare 額度用完時仍會翻譯失敗；Groq 只能當字少圖片的備援。
- 譯文品質與判定的嚴格程度都可能和 Claude 不同。

## Alternatives considered

- OpenRouter 的 `:free` 模型：拒絕，免費端點允許用內容訓練。
- Workers AI 的 `@cf/qwen/qwen3.8-27b`：語感略好，但一張圖約 740 Neurons，一天只夠十幾張；可用 `CLOUDFLARE_AI_MODEL` 切換。
- `llama-4-scout` 與 `mistral-small-3.1`：拒絕，前者夾帶英文說明，後者讀錯字。
- 在免費清單後面自動接 Anthropic：拒絕，額度用完時會悄悄開始花錢。

## Related

- ADR-0017、ADR-0018
- `services/image-translator/README.md`（「免費模型」）
