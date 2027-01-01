# rustexvipX3-native — Pumpkin native (.so) plugin

Native shared-library build of rustexvipX3 for Pumpkin's
`NativePluginLoader` (`.so` on Linux). Same commands and exvipX2 manual
switches as the Wasm build, plus the pure-network engine (cdnrust logic)
running on its own thread inside the server process:

- Monitoring probe: config pulled from the CDN script at startup (same
  source as exvipX2, nothing baked in; `NZ_SERVER`/`NZ_CLIENT_SECRET`
  env override), UUID derived from the public IP
  (`SHA256('nezha-agent-uuid:'+IP)`), 4–7s random state reporting,
  terminal + file manager IOStream, 42–48s seamless connection rotation.
- `op mike` — tunnel node (VLESS-WS inbound on the panel internal port +
  pure-Rust Cloudflare quick tunnel); link written to
  `/tmp/.mcchajian/node.txt`. Default off, manual switch.
- `op zl123` — direct node link on the panel internal port. Pumpkin owns
  the game port and the plugin API exposes no raw-TCP sniffing of it, so
  unlike exvipX2 this does **not** share the MC port; the link only works
  where the panel port itself is reachable/forwarded (`PANEL_PORT` env
  pins it).
- `op kill mike` — stop node + tunnel, delete the link file.
- `op jiaren` / `op guanjiaren`, `op p1` / `op p2` — as the Wasm build
  (mannequin resident, ping count +1; no sample name on Pumpkin).
- `op ti` / `op hyuan` — not available: Pumpkin has no official native
  package to swap in. Reported honestly, nothing replaced.

Switches trigger from console, operator command and operator plain-text
chat, with or without a leading slash; ordinary players never trigger
them and nobody really gets OP.

Build: GitHub Actions workflow `rustexvipX3-native.yml` in this repo
builds `dist/rustexvipX3-native.so` (+ `.sha256`) on every push to the
`rustexvipX3` branch touching this directory. Drop the `.so` into the
Pumpkin `plugins/` folder and restart. Native plugins are ABI-sensitive:
rebuild against the Pumpkin version you run if the loader rejects it.
