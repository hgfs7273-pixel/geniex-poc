# GenieX LLM Server POC

## 這個資料夾做什麼
一個 Android App（Kotlin），內嵌 Qualcomm **GenieX SDK**（`com.qualcomm.qti:geniex-android:0.12.0`），
在手機上跑 **llama_cpp runtime + GGUF Q4_0 + Hexagon NPU**，並用 NanoHTTPD 對外提供
**OpenAI 相容 API**（`http://127.0.0.1:18182/v1`），讓 Minis 把手機本地模型當 provider 用。

## 為什麼建（對應需求）
2026-12-05/06 對話：現行 Termux llama.cpp 路線「GPU 卡 UI / 純 CPU 太慢」。
調研發現 GenieX 是 Qualcomm 官方 NPU 路線（不搶 Adreno、不卡 UI），但 Android 只給 SDK 不給 server
→ 自建 POC APK。對齊紀錄見 `/var/minis/shared/本地模型專案/HANDOFF.md` 與 daily log。

## 檔案清單
| 檔 | 用途 |
|---|---|
| `app/src/main/java/.../LlmEngine.kt` | GenieX SDK 封裝：pull/load/generate，nCtx=32768 |
| `app/src/main/java/.../ServerApi.kt` | NanoHTTPD：/health、/v1/models、/v1/chat/completions（stream+non-stream） |
| `app/src/main/java/.../ToolCallParser.kt` | 把 Qwen3 文字的 tool_call 標記轉成 OpenAI tool_calls（後備方案） |
| `app/src/main/java/.../MainActivity.kt` | UI：一键 拉模型→載入→啟動 server；NPU/CPU 切換 |
| `.github/workflows/build.yml` | GitHub Actions 編 debug APK（Artefact: geniex-server-debug-apk） |

## 怎麼執行／怎麼用
1. push 到 GitHub → Actions 跑 `Build debug APK` → 下載 `app-debug.apk`
2. 手機安裝並開啟 App → 按「1. 拉模型 + 載入 + 啟動伺服器」
3. Minis 新增 provider：`http://127.0.0.1:18182/v1`（API key 任填）
4. 沙盒連通性驗證：`curl http://127.0.0.1:18182/health`

## 已知問題／下一步
- ⚠️ **未實機驗證**：GenieX llama_cpp NPU + nCtx 32768 是否撐得住（POC 首要目標）
- ⚠️ tools 是否被 `applyChatTemplate` 正確吃進去（Demo App 預設關閉 function call）
- 串流是先收完再吐 SSE（最小實作）；Minis 若需真串流再改
- 對話快取/多輪管理未實作（每次請求送完整 messages，靠 GenieX 內部 prefix cache）
