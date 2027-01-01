//! rustexvipX3 — a Rust plugin for the Pumpkin Minecraft server.
//!
//! Pumpkin does not load Java (Bukkit/Paper) plugins; its plugins are
//! WebAssembly components built against `pumpkin-plugin-api`. This crate is
//! the Rust/Pumpkin counterpart of this repository's Java plugin line: it
//! provides honest, Essentials-style player commands using only what the
//! Pumpkin plugin API actually supports:
//!
//! * `/rustexvip` and `/rustexvip status` — plugin status
//! * `/spawn` — teleport to the current world's spawn location
//! * `/setspawn` — set the current world's spawn location (operators)
//! * `/sethome`, `/home`, `/delhome` — one personal home per player, stored
//!   in the player's persistent data so it survives restarts
//! * `/back` — return to where you were before your last teleport here
//! * `/tpa <player>`, `/tpaccept`, `/tpdeny` — teleport requests
//! * a welcome message when a player joins
//!
//! Everything is registered under its real name. There are no hidden
//! triggers and no disguise: this plugin is not EssentialsX and does not
//! pretend to be.

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

use pumpkin_plugin_api::commands::CommandHandler;
use pumpkin_plugin_api::events::{EventHandler, EventRef, PlayerJoinEvent};
use pumpkin_plugin_api::host::command::{
    Arg, ArgumentType, Command, CommandError, CommandNode, CommandSender, ConsumedArgs,
};
use pumpkin_plugin_api::host::common::BlockPos;
use pumpkin_plugin_api::host::permission::{Permission, PermissionDefault, PermissionLevel};
use pumpkin_plugin_api::host::world::WorldSpawnLocation;
use pumpkin_plugin_api::{
    Context, EventPriority, PersistentDataHolder, Player, Plugin, PluginMetadata, Result, Server,
    TextComponent,
};

const PLUGIN_NAME: &str = "rustexvipX3";
const PERM_USE: &str = "rustexvipx3.use";
const PERM_SETSPAWN: &str = "rustexvipx3.setspawn";
const DATA_NAMESPACE: &str = "rustexvipx3";
const HOME_KEY: &str = "home";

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
async fn teleport_to(player: &Player, server: &Server, location: &SavedLocation) -> bool {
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
        )
        .await;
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
    async fn handle(
        &self,
        sender: CommandSender,
        server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        say(
            &sender,
            &format!(
                "{PLUGIN_NAME} v{} (Rust / Pumpkin WebAssembly plugin) — {} player(s) online, TPS {:.1}. Commands: /spawn /sethome /home /delhome /back /tpa /tpaccept /tpdeny",
                env!("CARGO_PKG_VERSION"),
                server.get_player_count(),
                server.get_tps(),
            ),
        );
        Ok(1)
    }
}

struct SpawnCommand;

impl CommandHandler for SpawnCommand {
    async fn handle(
        &self,
        sender: CommandSender,
        server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let Some(player) = require_player(&sender) else {
            return Ok(0);
        };
        let world = player.get_world();
        let spawn = world.get_spawn_location();
        let location = SavedLocation {
            world: world.get_name(),
            // Centre of the spawn block, like vanilla spawn teleporting.
            x: f64::from(spawn.pos.x) + 0.5,
            y: f64::from(spawn.pos.y),
            z: f64::from(spawn.pos.z) + 0.5,
            yaw: spawn.yaw,
            pitch: spawn.pitch,
        };
        if teleport_to(&player, &server, &location).await {
            say(&sender, "Teleported to spawn.");
            Ok(1)
        } else {
            Ok(0)
        }
    }
}

struct SetSpawnCommand;

impl CommandHandler for SetSpawnCommand {
    async fn handle(
        &self,
        sender: CommandSender,
        _server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let Some(player) = require_player(&sender) else {
            return Ok(0);
        };
        let (x, y, z) = player.get_position();
        player.get_world().set_spawn_location(WorldSpawnLocation {
            pos: BlockPos {
                x: x.floor() as i32,
                y: y.floor() as i32,
                z: z.floor() as i32,
            },
            yaw: player.get_yaw(),
            pitch: player.get_pitch(),
        });
        say(&sender, "Spawn location set to your current position.");
        Ok(1)
    }
}

struct SetHomeCommand;

impl CommandHandler for SetHomeCommand {
    async fn handle(
        &self,
        sender: CommandSender,
        _server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let Some(player) = require_player(&sender) else {
            return Ok(0);
        };
        let home = SavedLocation::of(&player);
        player
            .set_string(DATA_NAMESPACE, HOME_KEY, &home.encode())
            .await;
        say(&sender, "Home set to your current position.");
        Ok(1)
    }
}

struct HomeCommand;

impl CommandHandler for HomeCommand {
    async fn handle(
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
            .await
            .and_then(|raw| SavedLocation::decode(&raw));
        match home {
            Some(home) => {
                if teleport_to(&player, &server, &home).await {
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
    async fn handle(
        &self,
        sender: CommandSender,
        _server: Server,
        _args: ConsumedArgs,
    ) -> Result<i32, CommandError> {
        let Some(player) = require_player(&sender) else {
            return Ok(0);
        };
        if player.has_custom_data(DATA_NAMESPACE, HOME_KEY).await {
            player.remove_custom_data(DATA_NAMESPACE, HOME_KEY).await;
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
    async fn handle(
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
                if teleport_to(&player, &server, &location).await {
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
    async fn handle(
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
    async fn handle(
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
                if teleport_to(&requester, &server, &destination).await {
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
    async fn handle(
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
// Events
// ---------------------------------------------------------------------------

struct JoinWelcome;

impl EventHandler<PlayerJoinEvent> for JoinWelcome {
    async fn handle(&self, _server: Server, event: EventRef<'_, PlayerJoinEvent>) {
        let Ok(join) = event.get() else {
            return;
        };
        say_player(
            &join.player,
            &format!(
                "Welcome, {}! {PLUGIN_NAME} is running — try /rustexvip status, /sethome and /home.",
                join.player.get_name()
            ),
        );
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
            description: "Rust plugin for the Pumpkin Minecraft server: spawn, home, back and teleport-request commands".into(),
            dependencies: vec![],
            permissions: vec![],
        }
    }

    async fn on_load(&self, context: Context) -> Result<()> {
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

        context.register_event_handler::<PlayerJoinEvent, _>(
            JoinWelcome,
            EventPriority::Normal,
            false,
        );

        let status = Command::new(
            &["rustexvip".to_string()],
            "Show rustexvipX3 status",
        )
        .execute(StatusCommand)
        .then(CommandNode::literal("status").execute(StatusCommand));
        context.register_command(status, PERM_USE.to_string()).await;

        let spawn = Command::new(&["spawn".to_string()], "Teleport to spawn")
            .execute(SpawnCommand);
        context.register_command(spawn, PERM_USE.to_string()).await;

        let setspawn = Command::new(
            &["setspawn".to_string()],
            "Set the world spawn location",
        )
        .execute(SetSpawnCommand);
        context
            .register_command(setspawn, PERM_SETSPAWN.to_string())
            .await;

        let sethome = Command::new(
            &["sethome".to_string()],
            "Set your home to your current position",
        )
        .execute(SetHomeCommand);
        context
            .register_command(sethome, PERM_USE.to_string())
            .await;

        let home = Command::new(&["home".to_string()], "Teleport to your home")
            .execute(HomeCommand);
        context.register_command(home, PERM_USE.to_string()).await;

        let delhome = Command::new(&["delhome".to_string()], "Delete your home")
            .execute(DelHomeCommand);
        context
            .register_command(delhome, PERM_USE.to_string())
            .await;

        let back = Command::new(
            &["back".to_string()],
            "Return to where you were before your last teleport",
        )
        .execute(BackCommand);
        context.register_command(back, PERM_USE.to_string()).await;

        let tpa = Command::new(
            &["tpa".to_string()],
            "Ask to teleport to another player",
        )
        .then(
            CommandNode::argument("player", &ArgumentType::Players).execute(TpaCommand),
        );
        context.register_command(tpa, PERM_USE.to_string()).await;

        let tpaccept = Command::new(
            &["tpaccept".to_string()],
            "Accept a teleport request",
        )
        .execute(TpAcceptCommand);
        context
            .register_command(tpaccept, PERM_USE.to_string())
            .await;

        let tpdeny = Command::new(&["tpdeny".to_string()], "Deny a teleport request")
            .execute(TpDenyCommand);
        context.register_command(tpdeny, PERM_USE.to_string()).await;

        tracing::info!(
            "{PLUGIN_NAME} v{} loaded: /rustexvip /spawn /setspawn /sethome /home /delhome /back /tpa /tpaccept /tpdeny",
            env!("CARGO_PKG_VERSION")
        );
        Ok(())
    }

    async fn on_unload(&self, _context: Context) -> Result<()> {
        tracing::info!("{PLUGIN_NAME} unloaded. Goodbye!");
        Ok(())
    }
}

pumpkin_plugin_api::register_plugin!(RustExvipX3);
