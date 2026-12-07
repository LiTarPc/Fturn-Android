FTcore 5.1.1: upstream free-turn-proxy master (LiTarPc/fturn-core commit
2c4e640c964700deaf4c0b27bfae3024631646e6). VK web-session auth (-vk-cookies-file),
VK WorkSpace guest provider (-provider workspace, calls.myteam.mail.ru links),
client-id ACK protocol (server must be 5.1.x too).

Android-specific additions on top of the upstream snapshot:
- internal/captchaipc: authenticated captcha IPC host (FTURN_EVENT + local HTTP),
  shared with the RAW core contract (PROTOCOL.md).
- cmd/client/workspace_captcha.go: wires the IPC host into the WorkSpace
  provider's automatic captcha solver. Without the IPC environment the CLI
  keeps upstream behavior (no solver).
- cmd/client/main.go: FREETURN_TRAFFIC_STATS=1 per-second [TRAFFIC] tx/rx feed
  for the Android proxy-only mode.

SOURCE.json pins every input and Go 1.27.4. Android/arm64, API 24+.
License: Happy Bunny License (LICENSE), covers the browser PoW code as well.

The captcha resource proxy uses /_p/<host><path> URLs with a
/generic_proxy?proxy_url= fallback; scripts/tests/captcha_resource_paths.mjs
pins the inject.js contract for both cores.
