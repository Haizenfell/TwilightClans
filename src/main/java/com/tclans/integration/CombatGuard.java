package com.tclans.integration;

import com.github.sirblobman.combatlogx.api.ICombatLogX;
import com.tclans.domain.ClanException;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Public CombatLogX API check also covers GUI/API teleports that bypass command preprocessing. */
public final class CombatGuard {
    private final JavaPlugin owner;
    private final AtomicBoolean reported=new AtomicBoolean();
    public CombatGuard(JavaPlugin owner){this.owner=owner;}
    public void requireAllowed(UUID playerId){
        if(!Bukkit.isPrimaryThread())throw new IllegalStateException("Combat checks require the server thread");
        var provider=Bukkit.getPluginManager().getPlugin("CombatLogX");
        if(provider==null)return;
        Player player=Bukkit.getPlayer(playerId);
        if(player==null)throw new ClanException("PLAYER_OFFLINE");
        try {
            if(!provider.isEnabled()||!(provider instanceof ICombatLogX api))throw new IllegalStateException("CombatLogX API unavailable");
            if(api.getCombatManager().isInCombat(player))throw new ClanException("IN_COMBAT");
        }catch(ClanException denied){throw denied;}
        catch(LinkageError|RuntimeException unavailable){
            if(reported.compareAndSet(false,true))owner.getLogger().warning("Clan home is blocked because CombatLogX could not be checked: "+unavailable);
            throw new ClanException("COMBAT_INTEGRATION_UNAVAILABLE");
        }
    }
    public boolean allowed(UUID player){try{requireAllowed(player);return true;}catch(ClanException denied){return false;}}
}
