package dev.deathtotem;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.io.File;
import java.io.IOException;
import java.util.*;

public final class DeathTotemPlugin extends JavaPlugin implements Listener {

    private static final int INV_SIZE = 41;

    private final Map<UUID, Totem> totems = new LinkedHashMap<>();
    private final LegacyComponentSerializer legacy = LegacyComponentSerializer.legacyAmpersand();
    private File dataFile;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "totems.yml");
        loadTotems();
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskTimer(this, this::tickAll, 1L, 1L);
    }

    @Override
    public void onDisable() {
        saveTotems();
        for (Totem t : totems.values()) despawn(t);
    }

    // ------------------------------------------------------------------ death

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent e) {
        if (e.getKeepInventory()) return;

        Player p = e.getEntity();
        PlayerInventory inv = p.getInventory();
        ItemStack[] contents = new ItemStack[INV_SIZE];
        boolean any = false;

        for (int i = 0; i < INV_SIZE; i++) {
            ItemStack it = inv.getItem(i);
            if (it == null || it.getType().isAir() || it.containsEnchantment(Enchantment.VANISHING_CURSE)) {
                contents[i] = new ItemStack(Material.AIR);
                continue;
            }
            contents[i] = it.clone();
            any = true;
        }
        if (!any) return;

        e.getDrops().clear(); // nothing drops on the floor, it all goes into the totem

        Location loc = p.getLocation().clone();
        loc.setYaw(0);
        loc.setPitch(0);
        double minY = loc.getWorld().getMinHeight() + 1;
        if (loc.getY() < minY) loc.setY(minY);

        Totem t = new Totem(UUID.randomUUID(), p.getUniqueId(), p.getName(), contents,
                System.currentTimeMillis(), loc);
        totems.put(t.id, t);
        saveTotems();
    }

    // ------------------------------------------------------------------- tick

    private void tickAll() {
        long now = System.currentTimeMillis();
        for (Totem t : new ArrayList<>(totems.values())) tick(t, now);
    }

    private void tick(Totem t, long now) {
        World w = t.base.getWorld();
        if (w == null) return;
        if (!w.isChunkLoaded(t.base.getBlockX() >> 4, t.base.getBlockZ() >> 4)) return;

        t.age++;
        ensureSpawned(t);

        // --- owner magnet / claim
        Player owner = Bukkit.getPlayer(t.owner);
        if (owner != null && owner.isOnline() && !owner.isDead() && owner.getWorld().equals(w)) {
            Location o = owner.getLocation();
            double d2 = o.distanceSquared(t.base);
            double magnet = getConfig().getDouble("magnet-radius", 6.0);
            if (d2 <= 1.2 * 1.2) {
                claim(t, owner);
                return;
            }
            if (d2 <= magnet * magnet) {
                double speed = getConfig().getDouble("magnet-speed", 0.3);
                Vector dir = o.toVector().subtract(t.base.toVector());
                double len = dir.length();
                if (len > 0.0001) {
                    t.base.add(dir.normalize().multiply(Math.min(len, speed)));
                }
            }
        }

        updateDisplays(t);

        // --- other players
        long protectMs = getConfig().getLong("protection-seconds", 600) * 1000L;
        long remaining = t.createdAt + protectMs - now;
        double msgRadius = getConfig().getDouble("message-radius", 1.5);
        Location center = t.base.clone().add(0, 1, 0);

        for (Player p : w.getNearbyPlayers(center, msgRadius)) {
            if (p.getUniqueId().equals(t.owner)) continue;
            if (p.isDead() || p.getGameMode() == GameMode.SPECTATOR) continue;

            if (remaining > 0) {
                long last = t.lastMessage.getOrDefault(p.getUniqueId(), 0L);
                if (now - last >= 3000) {
                    t.lastMessage.put(p.getUniqueId(), now);
                    long secs = (long) Math.ceil(remaining / 1000.0);
                    String msg;
                    if (secs >= 60) {
                        msg = getConfig().getString("messages.protected-minutes", "&6Protected for: &e%n% minute(s)")
                                .replace("%n%", String.valueOf((long) Math.ceil(secs / 60.0)));
                    } else {
                        msg = getConfig().getString("messages.protected-seconds", "&6Protected for: &e%n% second(s)")
                                .replace("%n%", String.valueOf(secs));
                    }
                    p.sendMessage(legacy.deserialize(msg));
                }
            } else if (isStandingOn(t, p)) {
                popOut(t, p);
                return;
            }
        }
    }

    private boolean isStandingOn(Totem t, Player p) {
        Location pl = p.getLocation();
        double dx = pl.getX() - t.base.getX();
        double dz = pl.getZ() - t.base.getZ();
        double dy = pl.getY() - t.base.getY();
        return dx * dx + dz * dz <= 0.9 * 0.9 && dy >= -0.5 && dy <= 1.0;
    }

    // ---------------------------------------------------------------- actions

    /** Owner touches the totem: everything goes back in its original slot, overflow drops. */
    private void claim(Totem t, Player p) {
        removeTotem(t);
        PlayerInventory inv = p.getInventory();
        List<ItemStack> overflow = new ArrayList<>();

        for (int i = 0; i < INV_SIZE && i < t.items.length; i++) {
            ItemStack it = t.items[i];
            if (it == null || it.getType().isAir()) continue;
            ItemStack cur = inv.getItem(i);
            if (cur == null || cur.getType().isAir()) {
                inv.setItem(i, it);
            } else {
                overflow.add(it);
            }
        }
        for (ItemStack it : overflow) {
            for (ItemStack left : inv.addItem(it).values()) {
                p.getWorld().dropItemNaturally(p.getLocation(), left);
            }
        }
        totemEffects(p.getLocation().add(0, 1, 0));
    }

    /** Someone else uses an unprotected totem: all items pop out on the ground. */
    private void popOut(Totem t, Player p) {
        removeTotem(t);
        Location drop = t.base.clone().add(0, 0.5, 0);
        for (ItemStack it : t.items) {
            if (it == null || it.getType().isAir()) continue;
            drop.getWorld().dropItemNaturally(drop, it);
        }
        totemEffects(drop);
    }

    private void totemEffects(Location loc) {
        float vol = (float) getConfig().getDouble("sound-volume", 1.5);
        loc.getWorld().playSound(loc, Sound.ITEM_TOTEM_USE, SoundCategory.PLAYERS, vol, 1f);
        loc.getWorld().spawnParticle(Particle.TOTEM_OF_UNDYING, loc, 60, 0.4, 0.6, 0.4, 0.4);
    }

    private void removeTotem(Totem t) {
        totems.remove(t.id);
        despawn(t);
        saveTotems();
    }

    // --------------------------------------------------------------- displays

    private ItemStack displayItem() {
        String mode = getConfig().getString("texture-mode", "VANILLA").toUpperCase(Locale.ROOT);
        ItemStack item;
        try {
            switch (mode) {
                case "HEAD": {
                    item = new ItemStack(Material.PLAYER_HEAD);
                    String b64 = getConfig().getString("head-texture-base64", "");
                    if (!b64.isBlank()) {
                        SkullMeta meta = (SkullMeta) item.getItemMeta();
                        PlayerProfile profile = Bukkit.createProfile(UUID.randomUUID(), "totem");
                        profile.setProperty(new ProfileProperty("textures", b64));
                        meta.setPlayerProfile(profile);
                        item.setItemMeta(meta);
                    }
                    return item;
                }
                case "ITEM_MODEL": {
                    item = new ItemStack(Material.TOTEM_OF_UNDYING);
                    ItemMeta meta = item.getItemMeta();
                    NamespacedKey key = NamespacedKey.fromString(getConfig().getString("item-model", "deathtotem:death_totem"));
                    if (key != null) meta.setItemModel(key);
                    item.setItemMeta(meta);
                    return item;
                }
                default:
                    return new ItemStack(Material.TOTEM_OF_UNDYING);
            }
        } catch (Exception ex) {
            getLogger().warning("Could not build totem item: " + ex.getMessage());
            return new ItemStack(Material.TOTEM_OF_UNDYING);
        }
    }

    private double bob(Totem t) {
        return 1.3 + Math.sin(t.age * 0.1) * 0.15;
    }

    private void ensureSpawned(Totem t) {
        World w = t.base.getWorld();
        double y = bob(t);

        if (t.itemDisplay == null || !t.itemDisplay.isValid()) {
            ItemStack item = displayItem();
            t.itemDisplay = w.spawn(t.base.clone().add(0, y, 0), ItemDisplay.class, d -> {
                d.setItemStack(item);
                d.setGlowing(true); // infinite glow
                d.setGlowColorOverride(Color.fromRGB(255, 215, 0));
                d.setBrightness(new Display.Brightness(15, 15));
                d.setBillboard(Display.Billboard.VERTICAL);
                d.setViewRange(2f);
                d.setTeleportDuration(2);
                d.setPersistent(false);
                d.setTransformation(new Transformation(
                        new Vector3f(), new AxisAngle4f(), new Vector3f(1.3f, 1.3f, 1.3f), new AxisAngle4f()));
            });
        }

        if (t.nameDisplay == null || !t.nameDisplay.isValid()) {
            String text = getConfig().getString("name-format", "&6%player%'s totem")
                    .replace("%player%", t.ownerName);
            Component name = legacy.deserialize(text);
            t.nameDisplay = w.spawn(t.base.clone().add(0, y + 1.0, 0), TextDisplay.class, d -> {
                d.text(name);
                d.setBillboard(Display.Billboard.CENTER);
                d.setAlignment(TextDisplay.TextAlignment.CENTER);
                d.setViewRange(2f);
                d.setTeleportDuration(2);
                d.setPersistent(false);
            });
        }
    }

    private void updateDisplays(Totem t) {
        double y = bob(t);
        if (t.itemDisplay != null && t.itemDisplay.isValid())
            t.itemDisplay.teleport(t.base.clone().add(0, y, 0));
        if (t.nameDisplay != null && t.nameDisplay.isValid())
            t.nameDisplay.teleport(t.base.clone().add(0, y + 1.0, 0));
    }

    private void despawn(Totem t) {
        if (t.itemDisplay != null) t.itemDisplay.remove();
        if (t.nameDisplay != null) t.nameDisplay.remove();
        t.itemDisplay = null;
        t.nameDisplay = null;
    }

    // ------------------------------------------------------------ persistence

    private void saveTotems() {
        YamlConfiguration yml = new YamlConfiguration();
        for (Totem t : totems.values()) {
            String p = "totems." + t.id;
            yml.set(p + ".owner", t.owner.toString());
            yml.set(p + ".owner-name", t.ownerName);
            yml.set(p + ".world", t.base.getWorld().getName());
            yml.set(p + ".x", t.base.getX());
            yml.set(p + ".y", t.base.getY());
            yml.set(p + ".z", t.base.getZ());
            yml.set(p + ".created", t.createdAt);
            yml.set(p + ".items", Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(t.items)));
        }
        try {
            getDataFolder().mkdirs();
            yml.save(dataFile);
        } catch (IOException ex) {
            getLogger().severe("Could not save totems.yml: " + ex.getMessage());
        }
    }

    private void loadTotems() {
        if (!dataFile.exists()) return;
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection sec = yml.getConfigurationSection("totems");
        if (sec == null) return;

        for (String key : sec.getKeys(false)) {
            try {
                ConfigurationSection s = sec.getConfigurationSection(key);
                World w = Bukkit.getWorld(s.getString("world", ""));
                if (w == null) continue;
                ItemStack[] items = ItemStack.deserializeItemsFromBytes(
                        Base64.getDecoder().decode(s.getString("items", "")));
                Location loc = new Location(w, s.getDouble("x"), s.getDouble("y"), s.getDouble("z"));
                Totem t = new Totem(UUID.fromString(key), UUID.fromString(s.getString("owner")),
                        s.getString("owner-name", "Unknown"), items, s.getLong("created"), loc);
                totems.put(t.id, t);
            } catch (Exception ex) {
                getLogger().warning("Skipping broken totem " + key + ": " + ex.getMessage());
            }
        }
        getLogger().info("Loaded " + totems.size() + " totem(s).");
    }
}
