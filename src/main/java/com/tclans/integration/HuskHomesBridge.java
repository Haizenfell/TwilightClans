package com.tclans.integration;

import net.william278.huskhomes.api.HuskHomesAPI;
import net.william278.huskhomes.BukkitHuskHomes;
import com.tclans.domain.ClanException;
import net.william278.huskhomes.position.Position;
import net.william278.huskhomes.teleport.TeleportationException;
import net.william278.huskhomes.util.TransactionResolver;
import net.william278.huskhomes.event.TeleportEvent;
import net.william278.huskhomes.event.TeleportWarmupCancelledEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

/** Uses HuskHomes' own timed teleport, cooldown, economy and event validation. */
public final class HuskHomesBridge implements AutoCloseable, Listener {
    public record HomePosition(String serverId, UUID worldId, String worldName,
                               double x, double y, double z, float yaw, float pitch) {
        public HomePosition {
            Objects.requireNonNull(serverId); Objects.requireNonNull(worldId); Objects.requireNonNull(worldName);
            if (serverId.isBlank() || serverId.length() > 128 || worldName.isBlank() || worldName.length() > 128
                    || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || !Float.isFinite(yaw) || !Float.isFinite(pitch))
                throw new IllegalArgumentException("Invalid clan home position");
        }
    }
    public enum Status { STARTED, REJECTED, UNAVAILABLE, REPORTED_BY_PROVIDER }
    public record TeleportRequest(Status status, String detail) {}
    /** Called only by the synchronous source teleport event; implementations must not perform I/O. */
    @FunctionalInterface public interface TeleportAccess {
        boolean allowed(UUID player, UUID clan, HomePosition home);
    }
    /** Local configuration only; HuskHomes 4.11.1 exposes no broker connectivity/health probe. */
    public record NetworkStatus(boolean available,boolean crossServer,boolean brokerConfigured,
                                String serverId,String database,String broker) {
        public boolean configuredForNetwork(){return available&&crossServer&&brokerConfigured
                &&!serverId.isBlank()&&java.util.Set.of("MYSQL","MARIADB","POSTGRESQL").contains(database);}
        /** @deprecated Reports broker object presence, not a connected transport. */
        @Deprecated(forRemoval=false)
        public boolean brokerReady(){return brokerConfigured;}
        /** @deprecated Use {@link #configuredForNetwork()}; this never probed connectivity. */
        @Deprecated(forRemoval=false)
        public boolean readyForNetwork(){return configuredForNetwork();}
    }

    private final MainThreadCalls main;
    private final JavaPlugin owner;
    private final boolean requireCrossServer;
    private final TeleportAccess access;
    private final SourceGuard guard;
    private final BukkitTask expiryTask;
    private static final UUID LEGACY_CLAN=new UUID(0,0);
    private static final LegacyComponentSerializer LEGACY=LegacyComponentSerializer.builder().character('&').hexColors().build();

    public HuskHomesBridge(JavaPlugin owner, int maxQueued) {this(owner,maxQueued,true);}
    public HuskHomesBridge(JavaPlugin owner,int maxQueued,boolean requireCrossServer){this(owner,maxQueued,requireCrossServer,(player,clan,home)->true);}
    public HuskHomesBridge(JavaPlugin owner,int maxQueued,boolean requireCrossServer,TeleportAccess access){
        this.owner=Objects.requireNonNull(owner);this.main=new MainThreadCalls(owner,maxQueued);this.requireCrossServer=requireCrossServer;
        this.access=Objects.requireNonNull(access);this.guard=new SourceGuard(maxQueued,Duration.ofMinutes(5).toNanos());
        Bukkit.getPluginManager().registerEvents(this,owner);
        expiryTask=Bukkit.getScheduler().runTaskTimer(owner,()->guard.expire(System.nanoTime()),20L,20L);
    }
    /** Reads local provider configuration; does not probe Redis, its subscriber or remote routes. */
    public CompletionStage<NetworkStatus> networkStatus(){return main.submit(HuskHomesBridge::network);}

    public CompletionStage<HomePosition> capture(UUID playerId) {
        return main.submit(() -> {
            HuskHomesAPI api = api();
            requireNetwork();
            Player player = Objects.requireNonNull(Bukkit.getPlayer(playerId), "Player is not on this server");
            Position p = api.adaptUser(player).getPosition();
            return new HomePosition(api.getServer(), p.getWorld().getUuid(), p.getWorld().getName(),
                    p.getX(), p.getY(), p.getZ(), p.getYaw(), p.getPitch());
        });
    }

    /** STARTED confirms request acceptance only. HuskHomes reports completion/cancellation itself. */
    public CompletionStage<TeleportRequest> requestTeleport(UUID playerId, HomePosition home) {
        return requestTeleport(playerId,LEGACY_CLAN,home);
    }

    public CompletionStage<TeleportRequest> requestTeleport(UUID playerId,UUID clanId,HomePosition home) {
        Objects.requireNonNull(playerId);Objects.requireNonNull(clanId);Objects.requireNonNull(home);
        return main.submit(() -> {
            HuskHomesAPI api = api();
            requireNetwork();
            Player player = Bukkit.getPlayer(playerId);
            if (player == null) return new TeleportRequest(Status.UNAVAILABLE, "Player is not on this server");
            if(!access.allowed(playerId,clanId,home))return new TeleportRequest(Status.REJECTED,"Clan home access is not currently verified");
            var user = api.adaptUser(player);
            Position target = Position.at(home.x(), home.y(), home.z(), home.yaw(), home.pitch(),
                    net.william278.huskhomes.position.World.from(home.worldName(), home.worldId()), home.serverId());
            var teleport=api.teleportBuilder().teleporter(user).executor(user).target(target)
                    .actions(TransactionResolver.Action.HOME_TELEPORT).toTimedTeleport();
            if(!guard.register(teleport,playerId,clanId,home,System.nanoTime()))
                return new TeleportRequest(Status.UNAVAILABLE,"Clan teleport queue is full");
            try {
                teleport.execute();
                return new TeleportRequest(Status.STARTED, "HuskHomes is processing the teleport");
            } catch (TeleportationException error) {
                guard.remove(teleport);
                error.displayMessage(user);
                return new TeleportRequest(Status.REPORTED_BY_PROVIDER, error.getType().name());
            } catch(RuntimeException error){
                // An unexpected failure does not prove HH never scheduled its warmup/event.
                guard.revokeExact(teleport);throw error;
            }
        }).exceptionally(error -> new TeleportRequest(Status.UNAVAILABLE, "HuskHomes is unavailable"));
    }

    private static HuskHomesAPI api() {
        var plugin = Bukkit.getPluginManager().getPlugin("HuskHomes");
        if (plugin == null || !plugin.isEnabled()) throw new IllegalStateException("HuskHomes is unavailable");
        return HuskHomesAPI.getInstance();
    }
    private static NetworkStatus network(){
        var installed=Bukkit.getPluginManager().getPlugin("HuskHomes");
        if(!(installed instanceof BukkitHuskHomes provider)||!provider.isEnabled())return new NetworkStatus(false,false,false,"","","");
        var settings=provider.getSettings();
        return new NetworkStatus(true,settings.getCrossServer().isEnabled(),provider.getBroker().isPresent(),
                provider.getServerName(),settings.getDatabase().getType().name(),settings.getCrossServer().getBrokerType().name());
    }
    private void requireNetwork(){if(requireCrossServer&&!network().configuredForNetwork())throw new ClanException("HUSKHOMES_NETWORK_NOT_READY");}

    /** HH fires this after warmup, before its asynchronous source hand-off. Other teleports are untouched. */
    @EventHandler(priority=EventPriority.HIGHEST)
    public void finalSourceTeleport(TeleportEvent event){
        if(event.isCancelled()){guard.remove(event.getTeleport());return;}
        if(guard.check(event.getTeleport(),System.nanoTime(),access)==SourceGuard.Decision.DENIED){
            event.setCancelled(true);
            String message = owner.getConfig().getString("messages.home-access-revoked",
                    "&7[&#f06341⛨&7] &7Clan teleport cancelled: access changed or verification expired.");
            if (!message.isBlank()) event.getTeleport().getExecutor().sendMessage(LEGACY.deserialize(message));
        }
    }
    @EventHandler public void warmupCancelled(TeleportWarmupCancelledEvent event){guard.remove(event.getTimedTeleport());}
    @EventHandler public void quit(PlayerQuitEvent event){guard.revoke(event.getPlayer().getUniqueId());}

    @Override public void close() {main.close();expiryTask.cancel();HandlerList.unregisterAll(this);guard.clear();}

    /** Bounded exact-object correlation. Expiry/quit retains a weak denial until HH releases its request. */
    static final class SourceGuard {
        enum Decision { UNRELATED, ALLOWED, DENIED }
        private record Request(UUID player,UUID clan,HomePosition home,long expires,boolean revoked){
            Request revoke(){return revoked?this:new Request(player,clan,home,expires,true);}
        }
        private static final class IdentityKey extends WeakReference<Object> {
            private final int hash;
            IdentityKey(Object value,ReferenceQueue<Object> queue){super(value,queue);hash=System.identityHashCode(value);}
            @Override public int hashCode(){return hash;}
            @Override public boolean equals(Object other){
                Object value=get();return this==other||other instanceof IdentityKey key&&value!=null&&value==key.get();
            }
        }
        private final int capacity;
        private final long lifetime;
        private final ReferenceQueue<Object> collected=new ReferenceQueue<>();
        private final Map<IdentityKey,Request> requests=new HashMap<>();
        SourceGuard(int capacity,long lifetime){
            if(capacity<1||capacity>4096||lifetime<1)throw new IllegalArgumentException("Invalid source guard capacity/lifetime");
            this.capacity=capacity;this.lifetime=lifetime;
        }
        synchronized boolean register(Object teleport,UUID player,UUID clan,HomePosition home,long now){
            Objects.requireNonNull(teleport);Objects.requireNonNull(player);Objects.requireNonNull(clan);Objects.requireNonNull(home);
            expire(now);IdentityKey key=new IdentityKey(teleport,collected);
            if(requests.size()>=capacity||requests.containsKey(key))return false;
            requests.put(key,new Request(player,clan,home,now+lifetime,false));return true;
        }
        synchronized Decision check(Object teleport,long now,TeleportAccess access){
            expire(now);Request request=requests.remove(new IdentityKey(teleport,null));
            if(request==null)return Decision.UNRELATED;
            if(request.revoked())return Decision.DENIED;
            try{return access.allowed(request.player(),request.clan(),request.home())?Decision.ALLOWED:Decision.DENIED;}
            catch(RuntimeException failure){return Decision.DENIED;}
        }
        synchronized void remove(Object teleport){drain();requests.remove(new IdentityKey(teleport,null));}
        synchronized void revokeExact(Object teleport){drain();requests.computeIfPresent(new IdentityKey(teleport,null),(key,request)->request.revoke());}
        synchronized void revoke(UUID player){drain();requests.replaceAll((key,request)->request.player().equals(player)?request.revoke():request);}
        synchronized void expire(long now){drain();requests.replaceAll((key,request)->now-request.expires()>=0?request.revoke():request);}
        synchronized void clear(){requests.clear();while(collected.poll()!=null){}}
        private void drain(){for(var key=collected.poll();key!=null;key=collected.poll())requests.remove(key);}
    }
}
