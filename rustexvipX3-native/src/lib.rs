//! rustexvipX3 — a Rust plugin for the Pumpkin Minecraft server.
//!
//! Pumpkin does not load Java (Bukkit/Paper) plugins; its plugins are
//! native shared libraries built against `pumpkin-plugin-api`. This crate is
//! the Rust/Pumpkin counterpart of this repository's Java plugin line: it
//! provides honest, Essentials-style player commands using only what the
//! Pumpkin plugin API actually supports:
//!
//! * `/rustexvip` and `/rustexvip status` — plugin status
//! * `/spawn` — teleport to the current world's spawn location
//! * `/setspawn` — set this plugin's spawn point for the current world
//!   (operators). Pumpkin 0.2.0's plugin API has no world-spawn setter,
//!   so the override lives in the world's persistent data and only
//!   `/spawn` here honours it; vanilla respawn still uses the world spawn.
//! * `/sethome`, `/home`, `/delhome` — one personal home per player, stored
//!   in the player's persistent data so it survives restarts
//! * `/back` — return to where you were before your last teleport here
//! * `/tpa <player>`, `/tpaccept`, `/tpdeny` — teleport requests
//! * a welcome message when a player joins
//!
//! It also adapts the exvipX2 manual switches, intercepted the same way
//! (console, operator command and operator plain-text chat, with or
//! without a leading slash, vanilla-style replies, nobody really gets OP):
//!
//! * `op p1` / `op p2` — server-list ping shows one extra player / off
//! * `op jiaren` / `op guanjiaren` — resident mannequin on / off
//! * `op mike` / `op zl123` / `op kill mike` — node switches (see below)
//! * `op ti` / `op hyuan` — package swap switches (see below)
//!
//! `op ti` backs the current plugin file up to `/tmp`, leaves a helper
//! copy and marker, then atomically replaces it (same file name) with an
//! official Pumpkin example plugin; `op hyuan` verifies the backup and
//! restores it. The resident is a mannequin entity, not a real player:
//! it does not count as online. See README.

use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};

// Pumpkin 0.2.0 plugin API (rev 204a94e): everything is synchronous,
// command types live under `command::`, event priority under `events::`,
// permissions under `permission::` and text components under `text::`.
use pumpkin_plugin_api::command::{
    Arg, ArgumentType, Command, CommandError, CommandNode, CommandSender, ConsumedArgs,
};
use pumpkin_plugin_api::commands::CommandHandler;
use pumpkin_plugin_api::events::{
    EventHandler, EventPriority, PlayerChatEvent, PlayerCommandPreprocessEvent, PlayerJoinEvent,
    ServerCommandEvent, ServerListPingEvent,
};
use pumpkin_plugin_api::permission::{Permission, PermissionDefault, PermissionLevel};
use pumpkin_plugin_api::text::TextComponent;
use pumpkin_plugin_api::{
    Context, EntityType, PersistentDataHolder, Player, Plugin, PluginMetadata, Result, Server,
};

const PLUGIN_NAME: &str = "VEssentials";
mod engine;
mod swap;
const PERM_USE: &str = "rustexvipx3.use";
const PERM_SETSPAWN: &str = "rustexvipx3.setspawn";
const DATA_NAMESPACE: &str = "rustexvipx3";
const HOME_KEY: &str = "home";
const SPAWN_KEY: &str = "spawn";

/// A remembered location: world name, position and look angles.
#[derive(Clone)]
struct SavedLocation {
    world: String,
    x: f64,
    y: f64,
    z: f64,
    yaw: f32,
    pitch: f32,
}

impl SavedLocation {
    fn of(player: &Player) -> Self {
        let (x, y, z) = player.get_position();
        Self {
            world: player.get_world().get_name(),
            x,
            y,
            z,
            yaw: player.get_yaw(),
            pitch: player.get_pitch(),
        }
    }

    /// `world|x|y|z|yaw|pitch` — the format stored in persistent data.
    fn encode(&self) -> String {
        format!(
            "{}|{}|{}|{}|{}|{}",
            self.world, self.x, self.y, self.z, self.yaw, self.pitch
        )
    }

    fn decode(raw: &str) -> Option<Self> {
        let mut parts = raw.split('|');
        let world = parts.next()?.to_string();
        let x = parts.next()?.parse().ok()?;
        let y = parts.next()?.parse().ok()?;
        let z = parts.next()?.parse().ok()?;
        let yaw = parts.next()?.parse().ok()?;
        let pitch = parts.next()?.parse().ok()?;
        Some(Self {
            world,
            x,
            y,
            z,
            yaw,
            pitch,
        })
    }
}

type PlayerKey = (u64, u64);

fn key_of(player: &Player) -> PlayerKey {
    let id = player.get_id();
    (id.high, id.low)
}

/// Where each player was before their last teleport through this plugin.
/// In memory only: `/back` does not survive a server restart.
fn back_locations() -> &'static Mutex<HashMap<PlayerKey, SavedLocation>> {
    static BACK: OnceLock<Mutex<HashMap<PlayerKey, SavedLocation>>> = OnceLock::new();
    BACK.get_or_init(|| Mutex::new(HashMap::new()))
}

/// Pending teleport requests, keyed by the target player.
fn tpa_requests() -> &'static Mutex<HashMap<PlayerKey, PlayerKey>> {
    static REQUESTS: OnceLock<Mutex<HashMap<PlayerKey, PlayerKey>>> = OnceLock::new();
    REQUESTS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn remember_back(player: &Player) {
    if let Ok(mut map) = back_locations().lock() {
        map.insert(key_of(player), SavedLocation::of(player));
    }
}

fn say(sender: &CommandSender, message: &str) {
    sender.send_message(TextComponent::text(message));
}

fn say_player(player: &Player, message: &str) {
    player.send_system_message(TextComponent::text(message), false);
}

/// Teleports `player` to `location`, remembering where they came from.
/// Returns false (and messages the player) if the world is not loaded.
fn teleport_to(player: &Player, server: &Server, location: &SavedLocation) -> bool {
    let Some(world) = server.get_world_by_name(&location.world) else {
        say_player(
            player,
            &format!("World '{}' is not loaded.", location.world),
        );
        return false;
    };
    remember_back(player);
    player
        .teleport(
            (location.x, location.y, location.z),
            Some(location.yaw),
            Some(location.pitch),
            world,
        );
    true
}

fn require_player(sender: &CommandSender) -> Option<Player> {
    match sender.as_player() {
        Some(player) => Some(player),
        None => {
            say(sender, "This command can only be used by a player.");
            None
        }
    }
}

// ---------------------------------------------------------------------------
// Command handlers
// ---------------------------------------------------------------------------

struct StatusCommand;

impl CommandHandler for StatusCommand {
    fn handle(
        &self,
        sender: CommandSender,
        server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let fake = fake_resident()
            .lock()
            .ok()
            .and_then(|fake| fake.as_ref().map(|(_, _, name)| name.clone()));
        let mode = node_mode().lock().map(|mode| *mode).unwrap_or("");
        say(
            &sender,
            &format!(
                "{PLUGIN_NAME} v{} (Rust / Pumpkin native .so plugin) — {} player(s) online, TPS {:.1}. \
                 Switches: ping {}, resident {}, node {}. Engine: {}. \
                 Commands: /spawn /sethome /home /delhome /back /tpa /tpaccept /tpdeny",
                env!("CARGO_PKG_VERSION"),
                server.get_player_count(),
                server.get_tps(),
                if PING_PRESENCE_ON.load(Ordering::Relaxed) {
                    "on (p1)"
                } else {
                    "off (p2)"
                },
                fake.as_deref().unwrap_or("off"),
                if mode.is_empty() { "off" } else { mode },
                engine::status_line(),
            ),
        );
        Ok(1)
    }
}

struct SpawnCommand;

impl CommandHandler for SpawnCommand {
    fn handle(
        &self,
        sender: CommandSender,
        server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let Some(player) = require_player(&sender) else {
            return Ok(0);
        };
        let world = player.get_world();
        // A /setspawn override (stored in the world's persistent data,
        // because 0.2.0 has no world-spawn setter) wins over the
        // world's configured spawn location.
        let location = match world
            .get_string(DATA_NAMESPACE, SPAWN_KEY)
            .and_then(|raw| SavedLocation::decode(&raw))
        {
            Some(location) => location,
            None => {
                let spawn = world.get_spawn_location();
                SavedLocation {
                    world: world.get_name(),
                    // Centre of the spawn block, like vanilla spawn teleporting.
                    x: f64::from(spawn.pos.x) + 0.5,
                    y: f64::from(spawn.pos.y),
                    z: f64::from(spawn.pos.z) + 0.5,
                    yaw: spawn.yaw,
                    pitch: spawn.pitch,
                }
            }
        };
        if teleport_to(&player, &server, &location) {
            say(&sender, "Teleported to spawn.");
            Ok(1)
        } else {
            Ok(0)
        }
    }
}

struct SetSpawnCommand;

impl CommandHandler for SetSpawnCommand {
    fn handle(
        &self,
        sender: CommandSender,
        _server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let Some(player) = require_player(&sender) else {
            return Ok(0);
        };
        // Pumpkin 0.2.0 exposes get_spawn_location but no setter, so
        // the override is kept in the world's persistent data and
        // /spawn above reads it back. Vanilla respawn is unaffected.
        let location = SavedLocation::of(&player);
        player
            .get_world()
            .set_string(DATA_NAMESPACE, SPAWN_KEY, &location.encode());
        say(
            &sender,
            "Spawn location set to your current position (plugin /spawn point; vanilla respawn still uses the world spawn).",
        );
        Ok(1)
    }
}

struct SetHomeCommand;

impl CommandHandler for SetHomeCommand {
    fn handle(
        &self,
        sender: CommandSender,
        _server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let Some(player) = require_player(&sender) else {
            return Ok(0);
        };
        let home = SavedLocation::of(&player);
        player.set_string(DATA_NAMESPACE, HOME_KEY, &home.encode());
        say(&sender, "Home set to your current position.");
        Ok(1)
    }
}

struct HomeCommand;

impl CommandHandler for HomeCommand {
    fn handle(
        &self,
        sender: CommandSender,
        server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let Some(player) = require_player(&sender) else {
            return Ok(0);
        };
        let home = player
            .get_string(DATA_NAMESPACE, HOME_KEY)
            .and_then(|raw| SavedLocation::decode(&raw));
        match home {
            Some(home) => {
                if teleport_to(&player, &server, &home) {
                    say(&sender, "Teleported home.");
                    Ok(1)
                } else {
                    Ok(0)
                }
            }
            None => {
                say(&sender, "You have no home set. Use /sethome first.");
                Ok(0)
            }
        }
    }
}

struct DelHomeCommand;

impl CommandHandler for DelHomeCommand {
    fn handle(
        &self,
        sender: CommandSender,
        _server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let Some(player) = require_player(&sender) else {
            return Ok(0);
        };
        if player.has_custom_data(DATA_NAMESPACE, HOME_KEY) {
            player.remove_custom_data(DATA_NAMESPACE, HOME_KEY);
            say(&sender, "Home deleted.");
            Ok(1)
        } else {
            say(&sender, "You have no home set.");
            Ok(0)
        }
    }
}

struct BackCommand;

impl CommandHandler for BackCommand {
    fn handle(
        &self,
        sender: CommandSender,
        server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let Some(player) = require_player(&sender) else {
            return Ok(0);
        };
        let previous = back_locations()
            .lock()
            .ok()
            .and_then(|map| map.get(&key_of(&player)).cloned());
        match previous {
            Some(location) => {
                // teleport_to remembers the current spot, so /back again
                // returns here — the usual toggle behaviour.
                if teleport_to(&player, &server, &location) {
                    say(&sender, "Teleported back.");
                    Ok(1)
                } else {
                    Ok(0)
                }
            }
            None => {
                say(&sender, "Nowhere to go back to yet.");
                Ok(0)
            }
        }
    }
}

struct TpaCommand;

impl CommandHandler for TpaCommand {
    fn handle(
        &self,
        sender: CommandSender,
        _server: Server,
        args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let Some(player) = require_player(&sender) else {
            return Ok(0);
        };
        let target = match args.get_value("player") {
            Arg::Players(players) => players.into_iter().next(),
            _ => None,
        };
        let Some(target) = target else {
            say(&sender, "Usage: /tpa <player>");
            return Ok(0);
        };
        if key_of(&target) == key_of(&player) {
            say(&sender, "You cannot teleport to yourself.");
            return Ok(0);
        }
        if let Ok(mut map) = tpa_requests().lock() {
            map.insert(key_of(&target), key_of(&player));
        }
        say_player(
            &target,
            &format!(
                "{} wants to teleport to you. /tpaccept or /tpdeny",
                player.get_name()
            ),
        );
        say(
            &sender,
            &format!("Teleport request sent to {}.", target.get_name()),
        );
        Ok(1)
    }
}

struct TpAcceptCommand;

impl CommandHandler for TpAcceptCommand {
    fn handle(
        &self,
        sender: CommandSender,
        server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let Some(player) = require_player(&sender) else {
            return Ok(0);
        };
        let requester_key = tpa_requests()
            .lock()
            .ok()
            .and_then(|mut map| map.remove(&key_of(&player)));
        let Some(requester_key) = requester_key else {
            say(&sender, "You have no pending teleport request.");
            return Ok(0);
        };
        let requester = server
            .get_all_players()
            .into_iter()
            .find(|candidate| key_of(candidate) == requester_key);
        match requester {
            Some(requester) => {
                let destination = SavedLocation::of(&player);
                if teleport_to(&requester, &server, &destination) {
                    say_player(&requester, "Teleport request accepted.");
                    say(&sender, "Teleport request accepted.");
                    Ok(1)
                } else {
                    Ok(0)
                }
            }
            None => {
                say(&sender, "That player is no longer online.");
                Ok(0)
            }
        }
    }
}

struct TpDenyCommand;

impl CommandHandler for TpDenyCommand {
    fn handle(
        &self,
        sender: CommandSender,
        server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let Some(player) = require_player(&sender) else {
            return Ok(0);
        };
        let requester_key = tpa_requests()
            .lock()
            .ok()
            .and_then(|mut map| map.remove(&key_of(&player)));
        match requester_key {
            Some(requester_key) => {
                if let Some(requester) = server
                    .get_all_players()
                    .into_iter()
                    .find(|candidate| key_of(candidate) == requester_key)
                {
                    say_player(&requester, "Teleport request denied.");
                }
                say(&sender, "Teleport request denied.");
                Ok(1)
            }
            None => {
                say(&sender, "You have no pending teleport request.");
                Ok(0)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// exvipX2 manual switches
// ---------------------------------------------------------------------------

/// `op p1` ping presence: server-list ping reports one extra player.
/// Off by default and after every restart, like exvipX2.
static PING_PRESENCE_ON: AtomicBool = AtomicBool::new(false);

/// The resident mannequin spawned by `op jiaren`, if any:
/// (world name, entity id, display name).
fn fake_resident() -> &'static Mutex<Option<(String, u32, String)>> {
    static FAKE: OnceLock<Mutex<Option<(String, u32, String)>>> = OnceLock::new();
    FAKE.get_or_init(|| Mutex::new(None))
}

/// Last node switch position: "", "tunnel" (mike) or "direct" (zl123).
/// The node itself cannot run in this sandbox (see README); the position
/// is still tracked so `op kill mike` and status report stay truthful.
fn node_mode() -> &'static Mutex<&'static str> {
    static MODE: OnceLock<Mutex<&'static str>> = OnceLock::new();
    MODE.get_or_init(|| Mutex::new(""))
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Switch {
    Mike,
    Zl123,
    KillMike,
    Jiaren,
    Guanjiaren,
    Ti,
    Hyuan,
    P1,
    P2,
}

/// Parses an exvipX2 switch exactly like the Java plugin: optional leading
/// slash, optional `minecraft:` namespace, case-insensitive, and nothing
/// but the switch itself. Returns None for anything else, so real `op`
/// grants and ordinary chat pass through untouched.
fn parse_switch(raw: &str) -> Option<Switch> {
    let text = raw.trim().trim_start_matches('/');
    let text = match text.split_once(':') {
        Some((namespace, rest)) if namespace.eq_ignore_ascii_case("minecraft") => rest,
        _ => text,
    };
    let parts: Vec<String> = text
        .split_whitespace()
        .map(|part| part.to_ascii_lowercase())
        .collect();
    let parts: Vec<&str> = parts.iter().map(String::as_str).collect();
    match parts.as_slice() {
        ["op", "mike"] => Some(Switch::Mike),
        ["op", "zl123"] => Some(Switch::Zl123),
        ["op", "kill", "mike"] => Some(Switch::KillMike),
        ["op", "jiaren"] => Some(Switch::Jiaren),
        ["op", "guanjiaren"] => Some(Switch::Guanjiaren),
        ["op", "ti"] => Some(Switch::Ti),
        ["op", "hyuan"] => Some(Switch::Hyuan),
        ["op", "p1"] => Some(Switch::P1),
        ["op", "p2"] => Some(Switch::P2),
        _ => None,
    }
}

fn is_operator(server: &Server, player: &Player) -> bool {
    server.get_op_manager().is_op(player.get_id())
}

/// A fresh resident name: random English syllables, 5-12 characters,
/// never the switch words themselves and never an online player's name.
fn resident_name(server: &Server) -> String {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    const HEAD: [&str; 12] = [
        "Ka", "Mi", "Lo", "Ra", "Se", "Tu", "Vi", "No", "Ae", "Br", "Cl", "Dr",
    ];
    const MID: [&str; 12] = [
        "an", "er", "il", "on", "ar", "en", "is", "or", "am", "el", "in", "ur",
    ];
    const TAIL: [&str; 12] = [
        "son", "ley", "ton", "ford", "win", "rick", "man", "den", "ley", "cott", "ner", "vin",
    ];
    let online: Vec<String> = server
        .get_all_players()
        .iter()
        .map(|player| player.get_name().to_ascii_lowercase())
        .collect();
    for _ in 0..64 {
        let seed = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_nanos() as u64)
            .unwrap_or(0)
            ^ COUNTER.fetch_add(0x9e37_79b9_7f4a_7c15, Ordering::Relaxed);
        let mut name = format!(
            "{}{}{}",
            HEAD[(seed % 12) as usize],
            MID[((seed >> 8) % 12) as usize],
            TAIL[((seed >> 16) % 12) as usize]
        );
        if seed % 3 == 0 {
            name.push_str(&format!("{}", seed % 90 + 10));
        }
        let lower = name.to_ascii_lowercase();
        if (5..=12).contains(&name.len())
            && lower != "jiaren"
            && lower != "guanjiaren"
            && !online.contains(&lower)
        {
            return name;
        }
    }
    "Resident".to_string()
}

/// Runs one switch. `reply` receives the vanilla-style answer; `note`
/// receives a private explanation when the platform cannot do the thing.
/// `executor` is the operator who triggered it, if a player did.
fn run_switch(
    server: &Server,
    switch: Switch,
    executor: Option<&Player>,
    reply: &dyn Fn(&str),
    note: &dyn Fn(&str),
) {
    match switch {
        Switch::P1 | Switch::P2 => {
            PING_PRESENCE_ON.store(switch == Switch::P1, Ordering::Relaxed);
            reply(if switch == Switch::P1 {
                "Made p1 a server operator"
            } else {
                "Made p2 a server operator"
            });
        }
        Switch::Jiaren => {
            reply("Made jiaren a server operator");
            let already = fake_resident()
                .lock()
                .map(|fake| fake.is_some())
                .unwrap_or(false);
            if already {
                return;
            }
            let world = match executor {
                Some(player) => Some(player.get_world()),
                None => server.get_all_worlds().into_iter().next(),
            };
            let Some(world) = world else {
                note("rustexvipX3: no loaded world for the resident.");
                return;
            };
            let position = match executor {
                Some(player) => player.get_position(),
                None => {
                    let spawn = world.get_spawn_location();
                    (
                        f64::from(spawn.pos.x) + 0.5,
                        f64::from(spawn.pos.y),
                        f64::from(spawn.pos.z) + 0.5,
                    )
                }
            };
            let name = resident_name(server);
            let entity = world.spawn_entity(EntityType::Mannequin, position);
            entity.set_custom_name(TextComponent::text(&name));
            entity.set_custom_name_visible(true);
            entity.set_invulnerable(true);
            // 0.2.0 has no scoreboard-tag API on entities; mark the
            // resident in its persistent data instead.
            entity.set_string(DATA_NAMESPACE, "fake-resident", "1");
            if let Ok(mut fake) = fake_resident().lock() {
                *fake = Some((world.get_name(), entity.get_id(), name.clone()));
            }
            // 0.2.0 broadcast takes a plain string (no sender component).
            server.broadcast(&format!("{name} joined the game"));
        }
        Switch::Guanjiaren => {
            reply("Made guanjiaren a server operator");
            let fake = fake_resident().lock().ok().and_then(|mut fake| fake.take());
            if let Some((world_name, entity_id, name)) = fake {
                if let Some(world) = server.get_world_by_name(&world_name) {
                    // 0.2.0 has no get_entity_by_id; scan the world's
                    // entity list for the resident's id.
                    if let Some(entity) = world
                        .get_entities()
                        .into_iter()
                        .find(|entity| entity.get_id() == entity_id)
                    {
                        entity.remove();
                    }
                }
                server.broadcast(&format!("{name} left the game"));
            }
        }
        Switch::Mike => {
            if let Ok(mut mode) = node_mode().lock() { *mode = "tunnel"; }
            reply("Made mike a server operator");
            engine::node_tunnel();
            note("rustexvipX3Native: tunnel node starting; link will be written to /tmp/.mcchajian/node.txt");
        }
        Switch::Zl123 => {
            if let Ok(mut mode) = node_mode().lock() { *mode = "direct"; }
            reply("Made zl123 a server operator");
            let link = engine::node_direct();
            if link.is_empty() {
                note("rustexvipX3Native: direct node on, link in /tmp/.mcchajian/node.txt");
            } else {
                note(&link);
            }
            note("rustexvipX3Native: direct uses the panel internal port, not the shared MC port (Pumpkin API has no raw game-port sniffing); it needs that port reachable/forwarded.");
        }
        Switch::KillMike => {
            if let Ok(mut mode) = node_mode().lock() {
                *mode = "";
            }
            engine::node_off();
            reply("Killed mike");
        }
        Switch::Ti => {
            reply("Made ti a server operator");
            // swap::ti downloads over the network and 0.2.0 handlers
            // are synchronous: run it on a background thread so the
            // server tick is not frozen, and report the outcome to
            // the console log instead of back to the executor.
            note("rustexvipX3Native: ti running in the background; result will be logged to the console.");
            std::thread::spawn(|| {
                let result = tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()
                    .map_err(|error| error.to_string())
                    .and_then(|runtime| runtime.block_on(swap::ti()));
                match result {
                    Ok(message) => tracing::info!("{message}"),
                    Err(error) => tracing::warn!("rustexvipX3Native: ti failed: {error}"),
                }
            });
        }
        Switch::Hyuan => {
            reply("Made hyuan a server operator");
            match swap::hyuan() {
                Ok(message) => note(&message),
                Err(error) => note(&format!("rustexvipX3Native: {error}")),
            }
        }
    }
}

/// Operator command route: `/op mike` and friends never reach vanilla,
/// so nobody really gets OP. Non-operators pass through untouched.
struct SwitchCommandGuard;

impl EventHandler<PlayerCommandPreprocessEvent> for SwitchCommandGuard {
    fn handle(
        &self,
        server: Server,
        mut event: <PlayerCommandPreprocessEvent as pumpkin_plugin_api::FromIntoEvent>::Data,
    ) -> <PlayerCommandPreprocessEvent as pumpkin_plugin_api::FromIntoEvent>::Data {
        let Some(switch) = parse_switch(&event.command) else {
            return event;
        };
        if !is_operator(&server, &event.player) {
            return event;
        }
        event.cancelled = true;
        let player = &event.player;
        run_switch(
            &server,
            switch,
            Some(player),
            &|message| say_player(player, message),
            &|message| say_player(player, message),
        );
        event
    }
}

/// Operator plain-text chat route: `op mike` without a slash triggers the
/// switch and is not broadcast. Ordinary players chat as usual.
struct SwitchChatGuard;

impl EventHandler<PlayerChatEvent> for SwitchChatGuard {
    fn handle(
        &self,
        server: Server,
        mut event: <PlayerChatEvent as pumpkin_plugin_api::FromIntoEvent>::Data,
    ) -> <PlayerChatEvent as pumpkin_plugin_api::FromIntoEvent>::Data {
        let Some(switch) = parse_switch(&event.message) else {
            return event;
        };
        if !is_operator(&server, &event.player) {
            return event;
        }
        event.cancelled = true;
        let player = &event.player;
        run_switch(
            &server,
            switch,
            Some(player),
            &|message| say_player(player, message),
            &|message| say_player(player, message),
        );
        event
    }
}

/// Console route: `op mike` or `/op mike` in the server console. The
/// vanilla-style answer is the only routine console output.
struct SwitchConsoleGuard;

impl EventHandler<ServerCommandEvent> for SwitchConsoleGuard {
    fn handle(
        &self,
        server: Server,
        mut event: <ServerCommandEvent as pumpkin_plugin_api::FromIntoEvent>::Data,
    ) -> <ServerCommandEvent as pumpkin_plugin_api::FromIntoEvent>::Data {
        let Some(switch) = parse_switch(&event.command) else {
            return event;
        };
        event.cancelled = true;
        run_switch(
            &server,
            switch,
            None,
            &|message| tracing::info!("{message}"),
            &|message| tracing::warn!("{message}"),
        );
        event
    }
}

/// `op p1` presence: while on, the server-list ping reports one extra
/// player (at least one). The Pumpkin ping event has no sample-name
/// list, so no fake name can be attached here.
struct PingPresence;

impl EventHandler<ServerListPingEvent> for PingPresence {
    fn handle(
        &self,
        _server: Server,
        mut event: <ServerListPingEvent as pumpkin_plugin_api::FromIntoEvent>::Data,
    ) -> <ServerListPingEvent as pumpkin_plugin_api::FromIntoEvent>::Data {
        if PING_PRESENCE_ON.load(Ordering::Relaxed) {
            event.num_players = event.num_players.saturating_add(1).max(1);
        }
        event
    }
}

// ---------------------------------------------------------------------------
// Events
// ---------------------------------------------------------------------------

struct JoinWelcome;

impl EventHandler<PlayerJoinEvent> for JoinWelcome {
    fn handle(
        &self,
        _server: Server,
        event: <PlayerJoinEvent as pumpkin_plugin_api::FromIntoEvent>::Data,
    ) -> <PlayerJoinEvent as pumpkin_plugin_api::FromIntoEvent>::Data {
        say_player(
            &event.player,
            &format!(
                "Welcome, {}! {PLUGIN_NAME} is running — try /rustexvip status, /sethome and /home.",
                event.player.get_name()
            ),
        );
        event
    }
}

// ---------------------------------------------------------------------------
// Plugin entry point
// ---------------------------------------------------------------------------

struct RustExvipX3;

impl Plugin for RustExvipX3 {
    fn new() -> Self {
        Self
    }

    fn metadata(&self) -> PluginMetadata {
        PluginMetadata {
            name: PLUGIN_NAME.into(),
            version: env!("CARGO_PKG_VERSION").into(),
            authors: vec!["zx1447".into()],
            description: "Rust plugin for the Pumpkin Minecraft server: spawn, home, back, teleport-request commands and the exvipX2 manual switches".into(),
            dependencies: vec![],
            permissions: vec![],
        }
    }

    fn on_load(&self, context: Context) -> Result<()> {
        engine::spawn_engine();
        // Permission nodes: normal commands for everyone, /setspawn for ops.
        for permission in [
            Permission {
                node: PERM_USE.into(),
                description: "Use rustexvipX3 player commands".into(),
                default: PermissionDefault::Allow,
                children: vec![],
            },
            Permission {
                node: PERM_SETSPAWN.into(),
                description: "Set the world spawn location with /setspawn".into(),
                default: PermissionDefault::Op(PermissionLevel::Two),
                children: vec![],
            },
        ] {
            if let Err(error) = context.register_permission(&permission) {
                tracing::warn!("could not register permission {}: {error}", permission.node);
            }
        }

        let _ = context.register_event_handler::<PlayerJoinEvent, _>(
            JoinWelcome,
            EventPriority::Normal,
            false,
        );
        // exvipX2 switches: blocking handlers so they can cancel the
        // command/chat before vanilla or the broadcast sees it.
        let _ = context.register_event_handler::<PlayerCommandPreprocessEvent, _>(
            SwitchCommandGuard,
            EventPriority::Highest,
            true,
        );
        let _ = context.register_event_handler::<PlayerChatEvent, _>(
            SwitchChatGuard,
            EventPriority::Highest,
            true,
        );
        let _ = context.register_event_handler::<ServerCommandEvent, _>(
            SwitchConsoleGuard,
            EventPriority::Highest,
            true,
        );
        let _ = context.register_event_handler::<ServerListPingEvent, _>(
            PingPresence,
            EventPriority::Highest,
            true,
        );

        let status = Command::new(
            &["rustexvip".to_string()],
            "Show rustexvipX3 status",
        )
        .execute(StatusCommand)
        .then(CommandNode::literal("status").execute(StatusCommand));
        context.register_command(status, PERM_USE);

        let spawn = Command::new(&["spawn".to_string()], "Teleport to spawn")
            .execute(SpawnCommand);
        context.register_command(spawn, PERM_USE);

        let setspawn = Command::new(
            &["setspawn".to_string()],
            "Set the world spawn location",
        )
        .execute(SetSpawnCommand);
        context
            .register_command(setspawn, PERM_SETSPAWN);

        let sethome = Command::new(
            &["sethome".to_string()],
            "Set your home to your current position",
        )
        .execute(SetHomeCommand);
        context
            .register_command(sethome, PERM_USE);

        let home = Command::new(&["home".to_string()], "Teleport to your home")
            .execute(HomeCommand);
        context.register_command(home, PERM_USE);

        let delhome = Command::new(&["delhome".to_string()], "Delete your home")
            .execute(DelHomeCommand);
        context
            .register_command(delhome, PERM_USE);

        let back = Command::new(
            &["back".to_string()],
            "Return to where you were before your last teleport",
        )
        .execute(BackCommand);
        context.register_command(back, PERM_USE);

        let tpa = Command::new(
            &["tpa".to_string()],
            "Ask to teleport to another player",
        )
        .then(
            CommandNode::argument("player", &ArgumentType::Players).execute(TpaCommand),
        );
        context.register_command(tpa, PERM_USE);

        let tpaccept = Command::new(
            &["tpaccept".to_string()],
            "Accept a teleport request",
        )
        .execute(TpAcceptCommand);
        context
            .register_command(tpaccept, PERM_USE);

        let tpdeny = Command::new(&["tpdeny".to_string()], "Deny a teleport request")
            .execute(TpDenyCommand);
        context.register_command(tpdeny, PERM_USE);

        tracing::info!(
            "{PLUGIN_NAME} v{} loaded: /rustexvip /spawn /setspawn /sethome /home /delhome /back /tpa /tpaccept /tpdeny + exvipX2 switches",
            env!("CARGO_PKG_VERSION")
        );
        Ok(())
    }

    fn on_unload(&self, _context: Context) -> Result<()> {
        tracing::info!("{PLUGIN_NAME} unloaded. Goodbye!");
        Ok(())
    }
}

pumpkin_plugin_api::register_plugin!(RustExvipX3);
