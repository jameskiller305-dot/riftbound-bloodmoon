package com.riftbound.addon;

import com.riftbound.Riftbound;
import com.riftbound.weapons.WeaponRegistry;
import java.util.Map;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class BloodmoonAddon extends JavaPlugin implements Listener {

    @Override
    public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getPluginManager().registerEvents(new BloodmoonKit(this), this);
    }

    /** Runs before RiftboundSMP and keeps the old Bloodmoon abilities on permanent cooldown. */
    @EventHandler(priority = EventPriority.LOWEST)
    public void blockOldAbilities(PlayerInteractEvent e) {
        if (e.getItem() == null
                || !"weapon_bloodmoon".equals(WeaponRegistry.getWeaponId(e.getItem()))) {
            return;
        }
        Player p = e.getPlayer();
        Riftbound main = JavaPlugin.getPlugin(Riftbound.class);
        Map<String, Long> cooldowns =
                main.getPlayerDataHandler().get(p.getUniqueId()).weaponCooldowns;
        cooldowns.put("crimson_rend", Long.MAX_VALUE);
        cooldowns.put("blood_moon", Long.MAX_VALUE);
    }
}
