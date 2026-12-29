# ADR-0018: Read the text of a picture with a local OCR engine

- Date: 2026-12-29

## Status

Accepted

## Context

圖片翻譯的第一步是找出圖上每段字的位置與內容。這一步只有一個來源：Google Cloud Vision。它需要有效的帳單帳戶與服務帳戶憑證，任一項失效時整個 Mode A 就停擺；部署腳本也因此在圖片翻譯開啟時強制要求 Google 憑證。`/v1` 的預設策略又是 `a_then_b`，Mode A 沒做好就會自動呼叫要付現金的圖片模型（Mode B）。

擁有者要的是免費讀字、譯文貼回原圖，主要情境是英文、日文與中文的手機截圖。

## Decision

- 圖上的字預設在 image-translator 程序內以 RapidOCR（PP-OCRv6 small，ONNX Runtime）讀取，由 `OCR_ENGINE` 選擇；`google` 保留原本的 Vision 路徑。入口仍是 `vision.ocr_words`，回傳型別不變；本機引擎的一行對應一個 `Word`，呼叫端不必知道來源。
- 模型隨釘死版本的套件安裝，SHA-256 在建置映像時與測試中核對。推論 session 由我們自己建立並交給 RapidOCR，因為它在模型雜湊不符時會自行上網下載。建好的映像要在沒有網路的容器裡讀出一張圖，才會推送與部署。
- 引擎第一次用到才載入；載入或推論失敗只讓該請求的 Mode A 失敗，不影響 `/healthz` 與文字翻譯。一次只讀一張圖，排隊時間算在請求的時限內；`OCR_THREADS`（預設 4）限制執行緒，並關閉 ONNX Runtime 執行緒的空轉等待。
- 判定一行字上下顛倒的門檻由套件預設的 0.9 提高到 0.98。
- 請求沒帶 `policy` 時的策略改由 `V1_DEFAULT_POLICY` 決定，預設 `a_only`。機器人不帶策略，所以 Java 端不用改。
- 部署腳本只在 `OCR_ENGINE=google` 時要求、寫入並掛載 Google 憑證。

## Consequences

### Positive

- 讀字不需要帳單帳戶、憑證或網路，圖片不再送到 Google；容器裡少一份憑證。
- 預設不會自動產生 OpenRouter 的現金費用。
- 換回 Google 或恢復 Mode B 只需要改設定並重新部署。

### Negative / trade-offs

- 圖片翻譯不是完全免費：規劃、翻譯與判定仍使用 Anthropic。
- 模型的字集只有中日漢字、假名與拉丁字母。韓文、俄文、泰文、阿拉伯文、希伯來文與印地文的**來源圖**讀不出來，越南文會掉一部分帶聲調的字母；要讀這些語言得用 `google`。
- 手寫、花體、很小的字可能比 Vision 差；測試用的是程式畫的圖，不是真實照片。
- 一行一個字框，沒有段落與語言資訊：來源語言由文字種類推測，Mode C（只在 lab）不再合併多行。
- 映像變大，辨識用的 CPU 與記憶體由主機負擔；多張圖同時來時會排隊。
- Mode A 做得不夠好時不再有圖片模型補救，較常只回譯文。
- 升級 `rapidocr` 可能換掉內建模型：雜湊測試會失敗，要重新量測辨識率、時間與記憶體後才能更新。

## Alternatives considered

- 恢復 Google 帳單或改以圖片模型為主：拒絕，與免費的目標相反。
- 移除 Vision 的程式與相依套件：拒絕，保留只多一個判斷，移除就失去備案與其他語言的來源圖。
- `rapidocr-onnxruntime` 套件：拒絕，已約兩年沒有新版，且相依非 headless 的 OpenCV。
- 依語言切換模型：拒絕，一組模型已涵蓋英文、日文與中文；多一組就多一份記憶體。
- 執行時才下載模型：拒絕，多一個會失敗的步驟，也多一個對外連線。

## Related

- ADR-0006、ADR-0017
- `services/image-translator/README.md`（「文字辨識引擎」）
