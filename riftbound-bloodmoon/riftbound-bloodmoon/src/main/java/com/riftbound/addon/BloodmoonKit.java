package com.riftbound.addon;

import com.riftbound.weapons.WeaponRegistry;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityRegainHealthEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;

/**
 * Bloodmoon kit.
 * Right click: Blood Requiem. Swap-hands key (F): Sanguine Storm.
 * Sneak + right click: Blood Domain. Passive: Heartbreaker (melee).
 * Damage and healing values are in health points (2 = 1 heart).
 */
public final class BloodmoonKit implements Listener {

    private static final String ID = "weapon_bloodmoon";

    // Heartbreaker
    private static final double STEAL = 0.15;
    private static final double HEAL_REDUCTION = 0.50;
    private static final long HEAL_REDUCTION_MS = 4000;

    // Blood Requiem
    private static final long REQUIEM_CD_MS = 12_000;
    private static final double WAVE_DAMAGE = 6.0;
    private static final double WAVE_HEAL = 1.0;
    private static final double WAVE_RANGE = 10.0;

    // Sanguine Storm
    private static final long STORM_CD_MS = 25_000;
    private static final double STORM_RADIUS = 5.0;
    private static final double STORM_DAMAGE = 10.0;
    private static final double STORM_HEAL_PER_ENEMY = 2.0;
    private static final double STORM_HEAL_CAP = 10.0;

    // Blood Domain
    private static final long DOMAIN_CD_MS = 90_000;
    private static final int DOMAIN_TICKS = 12 * 20;
    private static final double DOMAIN_RADIUS = 8.0;
    private static final double DOMAIN_DAMAGE_MULT = 1.25;
    private static final double DOMAIN_STEAL = 0.20;

    private static final Particle.DustOptions CRIMSON =
            new Particle.DustOptions(Color.fromRGB(150, 0, 20), 1.6f);

    private final JavaPlugin plugin;
    private final Map<String, Long> cooldowns = new HashMap<>();
    private final Map<UUID, Long> woundedUntil = new HashMap<>();
    private final Map<UUID, Location> domains = new HashMap<>();
    /** Players whose ability damage is being applied, so it does not count as melee. */
    private final Set<UUID> casting = new HashSet<>();

    public BloodmoonKit(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    // ---------------- input ----------------

    @EventHandler
    public void onRightClick(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        Action a = e.getAction();
        if (a != Action.RIGHT_CLICK_AIR && a != Action.RIGHT_CLICK_BLOCK) return;
        if (!isBloodmoon(e.getItem())) return;
        e.setCancelled(true);
        Player p = e.getPlayer();
        if (p.isSneaking()) {
            if (ready(p, "Blood Domain", DOMAIN_CD_MS)) bloodDomain(p);
        } else if (ready(p, "Blood Requiem", REQUIEM_CD_MS)) {
            bloodRequiem(p);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onSwap(PlayerSwapHandItemsEvent e) {
        Player p = e.getPlayer();
        if (!isBloodmoon(p.getInventory().getItemInMainHand())) return;
        e.setCancelled(true);
        if (ready(p, "Sanguine Storm", STORM_CD_MS)) sanguineStorm(p);
    }

    // ---------------- passive and domain bonuses ----------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBoost(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Player p
                && isBloodmoon(p.getInventory().getItemInMainHand())
                && insideDomain(p)) {
            e.setDamage(e.getDamage() * DOMAIN_DAMAGE_MULT);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSteal(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player p)) return;
        if (!(e.getEntity() instanceof LivingEntity target) || target instanceof ArmorStand) return;
        if (!isBloodmoon(p.getInventory().getItemInMainHand())) return;

        double dealt = Math.min(e.getFinalDamage(), target.getHealth());
        double ratio = insideDomain(p) ? DOMAIN_STEAL : 0;
        boolean melee = !casting.contains(p.getUniqueId())
                && e.getCause() == EntityDamageByEntityEvent.DamageCause.ENTITY_ATTACK;
        if (melee) {
            ratio += STEAL;
            woundedUntil.put(target.getUniqueId(), System.currentTimeMillis() + HEAL_REDUCTION_MS);
        }
        if (ratio > 0) p.heal(dealt * ratio);
    }

    @EventHandler(ignoreCancelled = true)
    public void onRegain(EntityRegainHealthEvent e) {
        Long until = woundedUntil.get(e.getEntity().getUniqueId());
        if (until == null) return;
        if (System.currentTimeMillis() > until) {
            woundedUntil.remove(e.getEntity().getUniqueId());
            return;
        }
        e.setAmount(e.getAmount() * (1 - HEAL_REDUCTION));
    }

    // ---------------- Blood Requiem ----------------

    private void bloodRequiem(Player p) {
        Map<UUID, Integer> hits = new HashMap<>();
        for (int i = 0; i < 3; i++) {
            new BukkitRunnable() {
                @Override
                public void run() {
                    if (p.isOnline() && !p.isDead()) wave(p, hits);
                }
            }.runTaskLater(plugin, i * 12L);
        }
    }

    /** One wave that travels forward and hits each enemy at most once. */
    private void wave(Player p, Map<UUID, Integer> hits) {
        Location origin = p.getLocation().add(0, 1, 0);
        Vector forward = origin.getDirection().setY(0);
        if (forward.lengthSquared() < 1.0E-4) return;
        forward.normalize();
        Vector side = new Vector(-forward.getZ(), 0, forward.getX());
        World world = origin.getWorld();
        Set<UUID> struck = new HashSet<>();
        world.playSound(origin, Sound.ENTITY_PLAYER_ATTACK_SWEEP, 1f, 0.6f);

        new BukkitRunnable() {
            double distance = 1.0;

            @Override
            public void run() {
                if (distance > WAVE_RANGE || !p.isOnline()) {
                    cancel();
                    return;
                }
                Location front = origin.clone().add(forward.clone().multiply(distance));
                for (double s = -2.0; s <= 2.0; s += 0.4) {
                    world.spawnParticle(Particle.DUST,
                            front.clone().add(side.clone().multiply(s)), 1, CRIMSON);
                }
                for (Entity entity : world.getNearbyEntities(front, 2.0, 1.5, 2.0)) {
                    if (!isEnemy(p, entity) || !struck.add(entity.getUniqueId())) continue;
                    LivingEntity target = (LivingEntity) entity;
                    hurt(p, target, WAVE_DAMAGE);
                    p.heal(WAVE_HEAL);
                    if (hits.merge(target.getUniqueId(), 1, Integer::sum) == 3) {
                        target.addPotionEffect(new PotionEffect(PotionEffectType.WITHER, 60, 0));
                    }
                }
                distance += 1.0;
            }
        }.runTaskTimer(plugin, 0L, 1L);
    }

    // ---------------- Sanguine Storm ----------------

    private void sanguineStorm(Player p) {
        Location center = p.getLocation().add(0, 1, 0);
        World world = center.getWorld();
        p.swingMainHand();
        for (int angle = 0; angle < 360; angle += 10) {
            double rad = Math.toRadians(angle);
            for (double r = 1.5; r <= STORM_RADIUS; r += 1.2) {
                world.spawnParticle(Particle.DUST,
                        center.clone().add(Math.cos(rad) * r, 0, Math.sin(rad) * r), 1, CRIMSON);
            }
        }
        world.playSound(center, Sound.ENTITY_GENERIC_EXPLODE, 1f, 0.7f);

        int count = 0;
        for (Entity entity : world.getNearbyEntities(center, STORM_RADIUS, 3.0, STORM_RADIUS)) {
            if (!isEnemy(p, entity)) continue;
            hurt(p, (LivingEntity) entity, STORM_DAMAGE);
            count++;
        }
        if (count > 0) p.heal(Math.min(count * STORM_HEAL_PER_ENEMY, STORM_HEAL_CAP));
    }

    // ---------------- Blood Domain ----------------

    private void bloodDomain(Player p) {
        UUID id = p.getUniqueId();
        Location center = p.getLocation();
        World world = center.getWorld();
        domains.put(id, center);
        world.playSound(center, Sound.ENTITY_WITHER_SPAWN, 1f, 0.8f);

        new BukkitRunnable() {
            int tick = 0;

            @Override
            public void run() {
                if (tick >= DOMAIN_TICKS || !p.isOnline() || p.isDead()) {
                    domains.remove(id);
                    cancel();
                    return;
                }
                ThreadLocalRandom random = ThreadLocalRandom.current();
                for (int i = 0; i < 30; i++) {
                    double rad = random.nextDouble(Math.PI * 2);
                    double r = DOMAIN_RADIUS * Math.sqrt(random.nextDouble());
                    world.spawnParticle(Particle.DUST, center.clone().add(
                            Math.cos(rad) * r, random.nextDouble(0.5, 6), Math.sin(rad) * r), 1, CRIMSON);
                }
                for (int angle = 0; angle < 360; angle += 8) {
                    double rad = Math.toRadians(angle);
                    world.spawnParticle(Particle.DUST, center.clone().add(
                            Math.cos(rad) * DOMAIN_RADIUS, 0.2, Math.sin(rad) * DOMAIN_RADIUS), 1, CRIMSON);
                }
                for (Entity entity : world.getNearbyEntities(center, DOMAIN_RADIUS, 6, DOMAIN_RADIUS)) {
                    if (isEnemy(p, entity) && inRadius(center, entity.getLocation())) {
                        ((LivingEntity) entity).addPotionEffect(
                                new PotionEffect(PotionEffectType.WEAKNESS, 30, 0));
                    }
                }
                tick += 5;
            }
        }.runTaskTimer(plugin, 0L, 5L);
    }

    // ---------------- helpers ----------------

    private void hurt(Player source, LivingEntity target, double amount) {
        casting.add(source.getUniqueId());
        try {
            target.damage(amount, source);
        } finally {
            casting.remove(source.getUniqueId());
        }
    }

    private boolean ready(Player p, String ability, long cooldownMs) {
        String key = p.getUniqueId() + ability;
        long now = System.currentTimeMillis();
        long left = cooldowns.getOrDefault(key, 0L) - now;
        if (left > 0) {
            p.sendActionBar('&', "&c" + ability + ": " + (left + 999) / 1000 + "s");
            return false;
        }
        cooldowns.put(key, now + cooldownMs);
        return true;
    }

    private boolean insideDomain(Player p) {
        Location center = domains.get(p.getUniqueId());
        return center != null && inRadius(center, p.getLocation());
    }

    private static boolean inRadius(Location center, Location at) {
        if (!center.getWorld().equals(at.getWorld())) return false;
        double dx = center.getX() - at.getX();
        double dz = center.getZ() - at.getZ();
        return dx * dx + dz * dz <= DOMAIN_RADIUS * DOMAIN_RADIUS;
    }

    private static boolean isEnemy(Player self, Entity entity) {
        return entity instanceof LivingEntity && !(entity instanceof ArmorStand) && !entity.equals(self);
    }

    private static boolean isBloodmoon(ItemStack item) {
        return item != null && ID.equals(WeaponRegistry.getWeaponId(item));
    }
}
