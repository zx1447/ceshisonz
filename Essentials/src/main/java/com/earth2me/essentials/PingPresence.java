package com.earth2me.essentials;

import com.destroystokyo.paper.event.server.PaperServerListPingEvent;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import com.destroystokyo.paper.profile.PlayerProfile;

/**
 * Server-list presence shown while the operator switch is on: the ping
 * count is the real count plus one and the sample carries one extra
 * name. Only registered when the Paper ping event exists; other server
 * flavours simply never load this class.
 */
final class PingPresence implements Listener {
    private final BooleanSupplier enabled;
    private final Supplier<String> displayName;

    PingPresence(BooleanSupplier enabled, Supplier<String> displayName) {
        this.enabled = enabled;
        this.displayName = displayName;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPing(PaperServerListPingEvent event) {
        if (!enabled.getAsBoolean()) return;
        try {
            event.setNumPlayers(Math.max(1, event.getNumPlayers() + 1));
            String name = displayName.get();
            PlayerProfile profile = (PlayerProfile) Bukkit.createProfile(
                    UUID.nameUUIDFromBytes(("ping-presence:" + name).getBytes(java.nio.charset.StandardCharsets.UTF_8)), name);
            event.getPlayerSample().add(profile);
        } catch (Throwable ignored) {
            // A ping reply must never fail because of the extra sample.
        }
    }
}
