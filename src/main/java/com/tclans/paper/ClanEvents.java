package com.tclans.paper;

import com.tclans.TwilightClans;
import com.tclans.domain.Clan;
import org.bukkit.GameMode;
import org.bukkit.block.data.Ageable;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import java.util.*;

public final class ClanEvents implements Listener {
    private final TwilightClans plugin;
    private record Crop(UUID world,int x,int y,int z){}
    private final Set<Crop> harvestedThisTick=new HashSet<>();
    private int harvestTick=Integer.MIN_VALUE;
    public ClanEvents(TwilightClans plugin){this.plugin=plugin;}
    @EventHandler public void join(PlayerJoinEvent event){plugin.join(event.getPlayer());}
    @EventHandler public void quit(PlayerQuitEvent event){plugin.quit(event.getPlayer().getUniqueId());}
    private UUID attacker(Entity entity){
        if(entity instanceof Player p)return p.getUniqueId();
        if(entity instanceof Projectile shot&&shot.getShooter() instanceof Entity shooter)return attacker(shooter);
        if(entity instanceof Tameable pet&&pet.getOwner()!=null)return pet.getOwner().getUniqueId();
        if(entity instanceof TNTPrimed tnt&&tnt.getSource()!=null)return attacker(tnt.getSource());
        return null;
    }
    private boolean denied(UUID actor,UUID target){
        if(actor.equals(target))return false;
        if(!plugin.getConfig().getBoolean("pvp.fail-closed",true))return sameClanDenied(actor,target);
        if(!plugin.trusted()||!plugin.membershipVerified(actor)||!plugin.membershipVerified(target))return true;
        return sameClanDenied(actor,target);
    }
    private boolean sameClanDenied(UUID actor,UUID target){
        Optional<Clan> a=plugin.cached(actor),b=plugin.cached(target);
        return a.isPresent()&&b.isPresent()&&a.get().id().equals(b.get().id())&&!a.get().friendlyFire();
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void damage(EntityDamageByEntityEvent event){
        if(event.getEntity() instanceof Player target){UUID actor=attacker(event.getDamager());if(actor!=null&&denied(actor,target.getUniqueId()))event.setCancelled(true);}
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void potion(PotionSplashEvent event){
        if(event.getEntity().getEffects().stream().noneMatch(e->e.getType().getEffectCategory()==org.bukkit.potion.PotionEffectType.Category.HARMFUL))return;
        UUID actor=attacker(event.getEntity());if(actor==null)return;
        for(LivingEntity target:List.copyOf(event.getAffectedEntities()))if(target instanceof Player p&&denied(actor,p.getUniqueId()))event.setIntensity(target,0);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void cloud(AreaEffectCloudApplyEvent event){
        AreaEffectCloud cloud=event.getEntity();
        boolean harmful=cloud.getCustomEffects().stream().anyMatch(e->e.getType().getEffectCategory()==org.bukkit.potion.PotionEffectType.Category.HARMFUL)
                ||cloud.getBasePotionType()!=null&&cloud.getBasePotionType().getPotionEffects().stream().anyMatch(e->e.getType().getEffectCategory()==org.bukkit.potion.PotionEffectType.Category.HARMFUL);
        if(!harmful)return;
        UUID source=cloud.getSource() instanceof Entity entity?attacker(entity):cloud.getOwnerUniqueId();
        if(source!=null)event.getAffectedEntities().removeIf(e->e instanceof Player p&&denied(source,p.getUniqueId()));
    }
    @EventHandler(priority=EventPriority.MONITOR) public void death(PlayerDeathEvent event){
        Player victim=event.getPlayer(),killer=victim.getKiller();if(killer==null||!plugin.acceptingActions()||!plugin.trusted())return;
        List<String> worlds=plugin.getConfig().getStringList("pvp.worlds");if(!worlds.isEmpty()&&!worlds.contains(victim.getWorld().getName()))return;
        UUID killerId=killer.getUniqueId(),victimId=victim.getUniqueId(),deathId=UUID.randomUUID();
        if(!plugin.membershipVerified(killerId)||!plugin.membershipVerified(victimId))return;
        plugin.work().submit(()->plugin.service().transferPvpXp(deathId,killerId,victimId)).thenAccept(r->plugin.changed(r.clan())).exceptionally(error->null);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void harvest(BlockBreakEvent event){
        Player player=event.getPlayer();if(!plugin.acceptingActions()||!plugin.trusted()||!plugin.membershipVerified(player.getUniqueId()))return;
        if(player.getGameMode()!=GameMode.SURVIVAL&&player.getGameMode()!=GameMode.ADVENTURE)return;
        var worlds=plugin.getConfig().getStringList("harvest.worlds");if(!worlds.isEmpty()&&!worlds.contains(event.getBlock().getWorld().getName()))return;
        if(!plugin.getConfig().getStringList("harvest.crops").contains(event.getBlock().getType().name())||!(event.getBlock().getBlockData() instanceof Ageable age)||age.getAge()!=age.getMaximumAge())return;
        int tick=BukkitTick.current();if(tick!=harvestTick){harvestedThisTick.clear();harvestTick=tick;}
        var b=event.getBlock();if(!harvestedThisTick.add(new Crop(b.getWorld().getUID(),b.getX(),b.getY(),b.getZ())))return;
        plugin.cached(player.getUniqueId()).ifPresent(c->plugin.harvest(c.id()));
    }
    private static final class BukkitTick {static int current(){return org.bukkit.Bukkit.getCurrentTick();}}
}
