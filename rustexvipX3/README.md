# rustexvipX3

A Rust plugin for the [Pumpkin](https://pumpkinmc.org) Minecraft server,
compiled to WebAssembly. It is the Rust/Pumpkin counterpart of this
repository's Java plugin line: Pumpkin does not load Java (Bukkit/Paper)
plugins at all, so the Java jar cannot run there — a Pumpkin plugin has to
be a `.wasm` component built against `pumpkin-plugin-api`.

This plugin is honestly named and described. It is **not** EssentialsX and
does not pretend to be. It provides Essentials-style player commands using
only what the Pumpkin plugin API actually supports.

## Commands

| Command | What it does | Permission |
| --- | --- | --- |
| `/rustexvip` or `/rustexvip status` | Show plugin version, online players and TPS | `rustexvipx3.use` (everyone) |
| `/spawn` | Teleport to the current world's spawn location | `rustexvipx3.use` |
| `/setspawn` | Set the current world's spawn location to where you stand | `rustexvipx3.setspawn` (operators, level 2+) |
| `/sethome` | Set your home to your current position | `rustexvipx3.use` |
| `/home` | Teleport to your home | `rustexvipx3.use` |
| `/delhome` | Delete your home | `rustexvipx3.use` |
| `/back` | Return to where you were before your last teleport through this plugin (using it again toggles back) | `rustexvipx3.use` |
| `/tpa <player>` | Ask to teleport to another player | `rustexvipx3.use` |
| `/tpaccept` | Accept a pending teleport request | `rustexvipx3.use` |
| `/tpdeny` | Deny a pending teleport request | `rustexvipx3.use` |

Players also get a short welcome message when they join.

Notes on storage:

- Your home is stored in your player persistent data
  (`rustexvipx3:home`), so it survives server restarts. One home per
  player.
- `/back` locations and pending `/tpa` requests are kept in memory only
  and are lost on restart. `/back` only remembers teleports made through
  this plugin, not deaths or other plugins' teleports.

## Installing on a Pumpkin server

1. Build the plugin (below) or download the `.wasm` artifact from the
   `rustexvipX3` GitHub Actions workflow.
2. Put `rustexvipX3.wasm` into the server's `plugins/` folder.
3. Restart the server.
4. Run `/plugins` in game or in the console — `rustexvipX3` should be
   listed. Then try `/rustexvip status`.

If the plugin does not appear, check that the server's Pumpkin build is
new enough for the `pumpkin:plugin@0.2.1` plugin API this crate targets,
and that plugins are enabled in `pumpkin.toml`.

## Building

You need Rust (edition 2024) with the `wasm32-wasip3` target:

```bash
rustup target add wasm32-wasip3
cd rustexvipX3
cargo build --release
```

`.cargo/config.toml` already selects the target, so the artifact lands at:

```
target/wasm32-wasip3/release/rustexvipX3.wasm
```

Why `wasm32-wasip3` and not `wasm32-wasip2`: older Pumpkin documentation
mentions `wasm32-wasip2`, but the current `pumpkin-plugin-api`
(`pumpkin:plugin@0.2.1`, async wit-bindgen) and its own component test
fixture compile for `wasm32-wasip3`. This crate follows the current API
source. The SDK is not on crates.io, so `Cargo.toml` depends on it from
git: `https://github.com/Pumpkin-MC/Pumpkin`, package
`pumpkin-plugin-api`.

## How this differs from the Java plugin (exvipX2)

- **Runtime**: Java jar on Paper/Bukkit vs. sandboxed WebAssembly
  component on Pumpkin. No JVM, no Bukkit API, no reflection/NMS.
- **API surface**: commands, events, player/world access and persistent
  data go through Pumpkin's typed WIT interfaces. Anything the host does
  not expose simply cannot be done from a plugin — for example there is
  no general filesystem or network access beyond what the host grants,
  and no way to load or replace other plugins.
- **Scope**: this crate implements the player-facing command set listed
  above. It deliberately does not reproduce any hidden triggers or
  server-external behaviour from other branches; every command is
  registered under its real name.

## What the Pumpkin API does not provide (yet)

Checked against the `pumpkin-plugin-api` source while writing this crate:

- No per-player multi-home storage helper — homes here use the generic
  persistent-data API with a single key; multiple named homes would just
  be more keys, but there is no built-in home system to reuse.
- No death-location event hookup is used for `/back`; the API exposes
  player events, but a Bukkit-style "last location before death" is not
  tracked by this plugin.
- No economy, kits, warps or permission-group system in the plugin API —
  those Essentials features have no host support to build on yet.
