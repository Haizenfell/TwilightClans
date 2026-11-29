package com.tclans.integration;

import com.tclans.TwilightClans;
import com.tclans.domain.*;
import com.twilight.claims.api.*;
import com.twilight.claims.api.network.NetworkClanProvider;
import com.twilight.claims.api.linked.*;
import com.twilight.claims.api.linked.event.LinkedClaimChangedEvent;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.world.WorldLoadEvent;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** One SQL slot across the network; the owning TClaims instance handles all local region behavior. */
public final class ClanRegions implements Listener,AutoCloseable {
    private final TwilightClans plugin;
    private final NetworkClanProvider networkProvider;
    private final LinkedClaimsApi claims;
    private volatile BoundaryStyle style;
    private org.bukkit.scheduler.BukkitTask recoveryTask;
    private final MainThreadCalls main;
    private final AutoCloseable policy;
    private final Map<UUID,Clan> hosted=new ConcurrentHashMap<>();
    private final Map<UUID,Long> versions=new ConcurrentHashMap<>();
    private final Set<UUID> busy=ConcurrentHashMap.newKeySet(),dirty=ConcurrentHashMap.newKeySet(),retry=ConcurrentHashMap.newKeySet();
    private final AtomicBoolean scanning=new AtomicBoolean();
    private record Notice(UUID player,UUID lifetime,boolean creation,LinkedClaimDefinition definition) {}
    private final Map<UUID,Notice> notices=new ConcurrentHashMap<>();
    private volatile boolean open=true;

    public ClanRegions(TwilightClans plugin){
        this.plugin=plugin;
        claims=Objects.requireNonNull(Bukkit.getServicesManager().load(LinkedClaimsApi.class),"TwilightClaims 2.1.0 API is required");
        style=ClaimBoundaryStyles.fromConfig(plugin.getConfig().getConfigurationSection("integrations.claims.boundaries"));
        main=new MainThreadCalls(plugin,512);
        policy=claims.registerPolicy(plugin,(actor,definition,action)->{
            Clan clan=hosted.get(definition.clanId());
            if(!plugin.acceptingActions()||!plugin.trusted()||clan==null||clan.version()<versions.getOrDefault(clan.id(),0L)||clan.status()!=Clan.Status.ACTIVE||clan.claim().filter(link->link.id().equals(definition.instanceId())
                    &&link.state()==ClaimLink.State.ACTIVE).isEmpty())return false;
            return action==LinkedClaimAction.GRANT_COOWNER?clan.owner().equals(actor):clan.permits(actor,ClanPermission.MANAGE_CLAIM);
        });
        networkProvider = new ClanDirectory(plugin);
        Bukkit.getServicesManager().register(NetworkClanProvider.class, networkProvider, plugin, org.bukkit.plugin.ServicePriority.Normal);
    }
    public void start(){
        scan();
        long ticks=20L*Math.max(1,plugin.getConfig().getLong("sync.claim-recovery-seconds",15));
        recoveryTask=Bukkit.getScheduler().runTaskTimer(plugin,this::scan,ticks,ticks);
    }
    public org.bukkit.scheduler.BukkitTask prepareReload(long seconds){
        long ticks=Math.multiplyExact(seconds,20L);
        return Bukkit.getScheduler().runTaskTimer(plugin,this::scan,ticks,ticks);
    }
    public void reload(BoundaryStyle next,org.bukkit.scheduler.BukkitTask preparedRecovery){
        style=Objects.requireNonNull(next);
        if(recoveryTask!=null)recoveryTask.cancel();
        recoveryTask=Objects.requireNonNull(preparedRecovery);
        for(UUID clan:List.copyOf(hosted.keySet()))request(clan);
    }
    public String diagnostic(){return "hosted="+hosted.size()+" pending="+busy.size()+" retries="+retry.size();}

    public void create(Player player,Integer radius){
        Clan clan=plugin.cached(player.getUniqueId()).orElseThrow(()->new ClanException("NOT_MEMBER"));
        if(!clan.permits(player.getUniqueId(),ClanPermission.MANAGE_CLAIM))throw new ClanException("NO_PERMISSION");
        if(clan.claim().isPresent())throw new ClanException("CLAIM_ALREADY_EXISTS");
        final ClaimBounds bounds;
        try{bounds=claims.initialBounds(player,radius);}catch(ClaimOperationException failure){claims.notifyFailure(player,failure);return;}
        var whitelist=plugin.getConfig().getStringList("integrations.claims.world-whitelist.worlds");
        if(plugin.getConfig().getBoolean("integrations.claims.world-whitelist.enabled",false)&&!whitelist.contains(player.getWorld().getName()))
            throw new ClanException("CLAIM_WORLD_DISABLED");
        UUID lifetime=UUID.randomUUID(),actor=player.getUniqueId(),world=player.getWorld().getUID();
        String server=plugin.getConfig().getString("server-name",plugin.nodeId());
        if(server==null||server.isBlank())server=plugin.nodeId();
        String targetServer=server;
        String worldName = player.getWorld().getName();
        plugin.action(actor,()->plugin.service().reserveClaim(lifetime,actor,clan.id(),plugin.nodeId(),targetServer,world,
                plugin.json.toJson(bounds),bounds.area(),worldName),result->{
            notices.put(clan.id(),new Notice(actor,lifetime,true,null));
            plugin.changed(result.clan());
            checkNotice(clan.id());
        });
    }
    public void delete(Player player){
        Clan clan=plugin.cached(player.getUniqueId()).orElseThrow(()->new ClanException("NOT_MEMBER"));
        ClaimLink link=clan.claim().orElseThrow(()->new ClanException("CLAIM_NOT_SET"));
        LinkedClaimDefinition before=definition(clan,link);
        plugin.action(player.getUniqueId(),()->plugin.service().requestClaimDeletion(UUID.randomUUID(),player.getUniqueId(),clan.id(),link.id()),result->{
            notices.put(clan.id(),new Notice(player.getUniqueId(),link.id(),false,before));
            plugin.changed(result.clan());
            checkNotice(clan.id());
        });
    }
    public void show(Player player){
        Clan clan=plugin.cached(player.getUniqueId()).orElseThrow(()->new ClanException("NOT_MEMBER"));
        ClaimLink link=clan.claim().orElseThrow(()->new ClanException("CLAIM_NOT_SET"));
        if(!plugin.nodeId().equals(link.nodeId()))throw new ClanException("CLAIM_WRONG_SERVER");
        try{claims.show(player,link.worldId(),link.id());}catch(ClaimOperationException failure){claims.notifyFailure(player,failure);}
    }
    public void validateHomePlacement(UUID actor,HuskHomesBridge.HomePosition position){
        Clan clan=plugin.cached(actor).orElseThrow(()->new ClanException("NOT_MEMBER"));
        ClaimLink link=clan.claim().orElseThrow(()->new ClanException("HOME_REQUIRES_CLAIM"));
        if(!plugin.nodeId().equals(link.nodeId())||!position.worldId().equals(link.worldId()))throw new ClanException("HOME_CLAIM_SERVER");
        LinkedClaimDefinition actual=claims.find(link.worldId(),link.id()).orElseThrow(()->new ClanException("CLAIM_NOT_SET"));
        ClaimBounds bounds=actual.bounds();
        if(position.x()<bounds.minX()||position.x()>=((double)bounds.maxX())+1||position.y()<bounds.minY()
                ||position.y()>=((double)bounds.maxY())+1||position.z()<bounds.minZ()||position.z()>=((double)bounds.maxZ())+1)
            throw new ClanException("HOME_OUTSIDE_CLAIM");
    }

    /** Accept events for hosted regions even when no clan member is online on this Paper node. */
    public void accept(Clan clan){
        if(!open||clan==null)return;
        AtomicBoolean newer=new AtomicBoolean();
        versions.compute(clan.id(),(id,version)->{
            if(version!=null&&version>clan.version())return version;
            completeNotice(clan);
            if(clan.claim().filter(link->plugin.nodeId().equals(link.nodeId())).isEmpty()){
                hosted.remove(id);retry.remove(id);
            }else hosted.compute(id,(key,old)->{
                if(old==null||old.version()<clan.version()){newer.set(true);return clan;}return old;
            });
            return clan.version();
        });
        if(newer.get())request(clan.id());
    }
    public void refresh(UUID clanId){if(hosted.containsKey(clanId))request(clanId);}
    private void request(UUID clanId){
        if(!open||!plugin.ready())return;
        dirty.add(clanId);
        if(!busy.add(clanId))return;
        dirty.remove(clanId);
        CompletableFuture<Void> task;
        try{task=plugin.work().submit(()->plugin.service().findClan(clanId)).thenCompose(found->{
            if(found.isEmpty()){hosted.remove(clanId);return CompletableFuture.completedFuture(null);}
            Clan clan=found.get();
            if(clan.claim().filter(link->plugin.nodeId().equals(link.nodeId())).isEmpty()){
                accept(clan);return CompletableFuture.completedFuture(null);
            }
            accept(clan);
            return main.submit(()->project(clan)).thenCompose(stage->stage);
        });}catch(RejectedExecutionException overloaded){busy.remove(clanId);retry.add(clanId);return;}
        task.whenComplete((ignored,failure)->{
            if(failure==null)retry.remove(clanId);
            else{retry.add(clanId);plugin.trace("Region update deferred: clan="+clanId+" cause="+TwilightClans.rootCause(failure));}
            busy.remove(clanId);
            if(open&&failure==null&&dirty.remove(clanId))request(clanId);
        });
    }
    private CompletableFuture<Void> project(Clan clan){
        if(versions.getOrDefault(clan.id(),0L)>clan.version())return CompletableFuture.completedFuture(null);
        ClaimLink link=clan.claim().orElseThrow();
        try{
            Optional<LinkedClaimDefinition> actual=claims.find(link.worldId(),link.id());
            if(link.state()==ClaimLink.State.DELETING||clan.status()!=Clan.Status.ACTIVE){
                claims.delete(link.worldId(),link.id());
                return persist(()->plugin.service().finishClaimDeletion(clan.id(),link.id()));
            }
            if(link.state()==ClaimLink.State.CREATING){
                Claim created=claims.create(definition(clan,link));
                return persist(()->plugin.service().activateClaim(clan.id(),link.id(),created.key().regionId(),plugin.json.toJson(created.bounds()),created.area()));
            }
            if(actual.isEmpty()){
                claims.delete(link.worldId(),link.id()); // Confirm absence on disk before releasing the global slot.
                return persist(()->plugin.service().confirmClaimAbsent(clan.id(),link.id(),plugin.nodeId()));
            }
            LinkedClaimDefinition expected=definition(clan,link).withBounds(actual.get().bounds());
            claims.update(expected); // Native no-op also checks actual WG access/style for drift.
            String bounds=plugin.json.toJson(actual.get().bounds());
            var world = Bukkit.getWorld(link.worldId());
            String worldName = world == null ? null : world.getName();
            if(!bounds.equals(link.boundsJson()) || worldName != null && !worldName.equals(clan.integrations().get("claim.world-name")))
                return persist(()->plugin.service().updateClaimBounds(clan.id(),link.id(),bounds,actual.get().bounds().area(),worldName));
            return CompletableFuture.completedFuture(null);
        }catch(ClaimOperationException failure){
            Notice notice=notices.remove(clan.id());
            if(notice!=null){Player actor=Bukkit.getPlayer(notice.player());if(actor!=null)claims.notifyFailure(actor,failure);}
            boolean rejected=Set.of(ClaimOperationException.Reason.INVALID_BOUNDS,ClaimOperationException.Reason.CONFLICT,
                    ClaimOperationException.Reason.NOT_ENOUGH_POINTS,ClaimOperationException.Reason.CANCELLED).contains(failure.getReason());
            if(link.state()==ClaimLink.State.CREATING&&rejected&&claims.find(link.worldId(),link.id()).isEmpty()){
                claims.delete(link.worldId(),link.id());
                return persist(()->plugin.service().failClaimCreation(clan.id(),link.id()));
            }
            return CompletableFuture.failedFuture(failure);
        }
    }
    private CompletableFuture<Void> persist(java.util.function.Supplier<ClanService.Result> action){
        return plugin.work().submit(action).thenAccept(result->{if(result.clan()!=null&&!result.code().equals("NO_CHANGE"))plugin.changed(result.clan());});
    }
    private LinkedClaimDefinition definition(Clan clan,ClaimLink link){
        Set<UUID> coOwners=new HashSet<>();
        clan.members().keySet().forEach(member->{if(clan.permits(member,ClanPermission.MANAGE_CLAIM)&&!member.equals(clan.owner()))coOwners.add(member);});
        return new LinkedClaimDefinition(clan.id(),link.id(),link.worldId(),clan.name(),clan.owner(),coOwners,clan.members().keySet(),
                clan.areaLimit(),style,plugin.json.fromJson(link.boundsJson(),ClaimBounds.class));
    }
    private void completeNotice(Clan clan){
        Notice notice=notices.get(clan.id());if(notice==null)return;
        if(notice.creation()&&(clan.status()!=Clan.Status.ACTIVE||clan.claim().filter(link->link.id().equals(notice.lifetime())).isEmpty())){
            notices.remove(clan.id(),notice);return;
        }
        boolean complete=notice.creation()?clan.claim().filter(link->link.id().equals(notice.lifetime())&&link.state()==ClaimLink.State.ACTIVE).isPresent():clan.claim().isEmpty();
        if(!complete||!notices.remove(clan.id(),notice))return;
        plugin.main(()->{Player player=Bukkit.getPlayer(notice.player());if(player==null)return;
            if(notice.creation())clan.claim().ifPresent(link->claims.notifyCreated(player,link.worldId(),link.id()));
            else claims.notifyDeleted(player,notice.definition());
        });
    }
    private void checkNotice(UUID clan){
        plugin.work().submit(()->plugin.service().findClan(clan)).thenAccept(found->found.ifPresent(this::accept))
                .exceptionally(failure->{plugin.trace("Region notice deferred: "+TwilightClans.rootCause(failure));return null;});
    }
    /** SQL snapshots of every hosted clan must be fresh before network trust can be restored. */
    public CompletableFuture<Void> reconcile(){
        return plugin.work().submit(()->{
            Set<UUID> found=new HashSet<>();UUID after=null;
            for(;;){
                List<Clan> batch=plugin.service().hostedClaims(plugin.nodeId(),after,100);
                for(Clan clan:batch){found.add(clan.id());accept(clan);}
                if(batch.size()<100)break;after=batch.getLast().id();
            }
            for(UUID id:List.copyOf(hosted.keySet()))if(!found.contains(id)){
                var current=plugin.service().findClan(id);
                if(current.isPresent())accept(current.get());
                else versions.compute(id,(key,version)->{hosted.remove(id);return Long.MAX_VALUE;});
            }
            return null;
        });
    }
    private void scan(){
        if(!open||!plugin.ready()||!scanning.compareAndSet(false,true))return;
        plugin.work().submit(()->{
            UUID after=null;
            for(;;){
                List<Clan> batch=plugin.service().hostedClaims(plugin.nodeId(),after,100);
                for(Clan clan:batch){
                    accept(clan);
                    if(retry.contains(clan.id())||clan.claim().map(link->link.state()!=ClaimLink.State.ACTIVE).orElse(false))request(clan.id());
                    else main.submit(()->{
                        try{
                            if(versions.getOrDefault(clan.id(),0L)>clan.version())return null;
                            ClaimLink link=clan.claim().orElseThrow();
                            var actual=claims.find(link.worldId(),link.id());
                            if(actual.isEmpty()||!plugin.json.toJson(actual.get().bounds()).equals(link.boundsJson()))request(clan.id());
                            else claims.update(definition(clan,link).withBounds(actual.get().bounds()));
                        }catch(RuntimeException unavailable){retry.add(clan.id());}
                        return null;
                    });
                }
                if(batch.size()<100)break;after=batch.getLast().id();
            }
            return null;
        }).whenComplete((ignored,failure)->{scanning.set(false);if(failure!=null)plugin.trace("Claim recovery deferred: "+TwilightClans.rootCause(failure));});
    }
    @EventHandler public void changed(LinkedClaimChangedEvent event){
        if(event.getActorId()==null&&event.getKind()!=LinkedClaimChangedEvent.Kind.DELETED)return;
        LinkedClaimDefinition claim=event.getDefinition();
        if(claim!=null)request(claim.clanId()); // Re-read actual native geometry; never commit out-of-order event snapshots.
    }
    @EventHandler public void worldLoaded(WorldLoadEvent event){scan();}
    @Override public void close(){open=false;Bukkit.getServicesManager().unregister(NetworkClanProvider.class,networkProvider);if(recoveryTask!=null)recoveryTask.cancel();main.close();notices.clear();try{policy.close();}catch(Exception ignored){}}
}
