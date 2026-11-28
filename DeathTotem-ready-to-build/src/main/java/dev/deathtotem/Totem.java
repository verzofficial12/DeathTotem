package dev.deathtotem;

import org.bukkit.Location;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.ItemStack;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** One death totem: stored items (41 slots, same indexes as PlayerInventory) + its display entities. */
public final class Totem {
    final UUID id;
    final UUID owner;
    final String ownerName;
    final ItemStack[] items;   // index 0-35 storage, 36-39 boots..helmet, 40 offhand
    final long createdAt;      // epoch millis
    final Location base;       // "feet" position, moves while magnetised

    ItemDisplay itemDisplay;
    TextDisplay nameDisplay;
    int age = 0;
    final Map<UUID, Long> lastMessage = new HashMap<>();

    Totem(UUID id, UUID owner, String ownerName, ItemStack[] items, long createdAt, Location base) {
        this.id = id;
        this.owner = owner;
        this.ownerName = ownerName;
        this.items = items;
        this.createdAt = createdAt;
        this.base = base;
    }
}
