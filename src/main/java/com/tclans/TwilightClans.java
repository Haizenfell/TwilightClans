package com.tclans;

import com.google.gson.Gson;
import com.tclans.api.ClansApi;
import com.tclans.domain.*;
import com.tclans.integration.*;
import com.tclans.paper.*;
import com.tclans.storage.Schema;
import com.tclans.sync.*;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.entity.Player;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import net.kyori.adventure.text.Component;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;
import java.util.logging.Level;

/** Paper only orchestrates futures; JDBC and Redis never run on an event/command thread. */
public final class TwilightClans extends JavaPlugin {
    public final Gson json = new Gson();
    private AsyncWork work;
    private Texts texts;
    private ClanMenus menus;
    private ClanCommands commands;
    private volatile FileConfiguration runtimeConfig;
    private volatile boolean reloadPending;
    private final AtomicInteger actionsInFlight=new AtomicInteger();
    private final List<BukkitTask> maintenanceTasks=new ArrayList<>();
    private DebugDiagnostics diagnostics;
    private final Set<UUID> purchases=ConcurrentHashMap.newKeySet();
    private final Map<UUID,Integer> chargedPurchases=new ConcurrentHashMap<>();
    private volatile ClanService service;
    private volatile boolean started;
    private HikariDataSource database;
    private volatile NetworkSync network;
    private final Object lifecycleFence = new Object();
    private boolean databaseClosed;
    private boolean networkClosed;
    private PresenceService presence;
    private VersionedCache<UUID,Clan> cache;
    private volatile String nodeId;
    private DefaultClansApi api;
    private ClanRegions regions;
    private HuskHomesBridge homes;
    private org.black_ixx.playerpoints.PlayerPointsAPI points;
    private CombatGuard combat;
    private volatile HuskHomesBridge.NetworkStatus homeNetwork;
    private final Set<UUID> active = ConcurrentHashMap.newKeySet();
    private final Set<UUID> known = ConcurrentHashMap.newKeySet();
    private final Map<UUID,UUID> membership = new ConcurrentHashMap<>();
    private final Map<UUID,PresenceService.Session> sessions = new ConcurrentHashMap<>();
    private final Map<UUID,AtomicLong> sessionEpochs=new ConcurrentHashMap<>();
    private final Map<UUID,Long> joiningSessions=new ConcurrentHashMap<>();
    private final Set<UUID> supersededSessions=ConcurrentHashMap.newKeySet();
    private final Object sessionFence=new Object();
    private final Map<UUID,AtomicLong> playerEpochs = new ConcurrentHashMap<>();
    private final Object membershipFence = new Object();
    private final Map<UUID,CompletableFuture<Optional<Clan>>> playerLoads = new ConcurrentHashMap<>();
    private final Map<UUID,CompletableFuture<Void>> clanLoads = new ConcurrentHashMap<>();
    private final Map<UUID,AtomicLong> harvest = new ConcurrentHashMap<>();
    private final AtomicBoolean flushing = new AtomicBoolean();
    private final AtomicBoolean presenceRunning = new AtomicBoolean();
    private final AtomicBoolean readingNotices = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile List<Clan> leaderboard = List.of();

    @Override public void onEnable() {
        try {
            saveDefaultConfig();
            runtimeConfig=ReloadConfiguration.load(this);
            texts = new Texts(getConfig());
            diagnostics = new DebugDiagnostics(this);
            work = new AsyncWork(positive("workers.threads",4), positive("workers.queue-capacity",256));
            menus = new ClanMenus(this);
            commands = new ClanCommands(this);
            Objects.requireNonNull(getCommand("clan")).setExecutor(commands);
            getCommand("clan").setTabCompleter(commands);
            Bukkit.getPluginManager().registerEvents(new ClanEvents(this),this);
            work.submit(() -> { initialize(); return null; }).whenComplete((unused,error) -> {
                if (error != null) { failStartup(error); return; }
                main(() -> {
                    try { startPaper(); }
                    catch (RuntimeException | LinkageError failure) { failStartup(failure); }
                });
            });
        } catch (Exception | LinkageError failure) { failStartup(failure); }
    }

    /** A failed asynchronous startup must not leave a green but unusable plugin behind. */
    private void failStartup(Throwable failure) {
        if (closed.get()) return;
        Runnable stop = () -> {
            if (closed.get() || !isEnabled()) return;
            getLogger().log(Level.SEVERE,"TwilightClans startup failed; disabling the plugin",rootCause(failure));
            getServer().getPluginManager().disablePlugin(this);
        };
        if (Bukkit.isPrimaryThread()) stop.run();
        else {
            try { Bukkit.getScheduler().runTask(this,stop); }
            catch (RuntimeException stopped) {
                // A concurrent server shutdown may already have disabled/cancelled our tasks.
                if (!closed.get() && isEnabled())
                    getLogger().log(Level.SEVERE,"TwilightClans startup failed while scheduling shutdown",rootCause(failure));
            }
        }
    }

    private void initialize() {
        try {
            nodeId = ServerIdentity.loadOrCreate(getDataFolder().toPath().resolve("server-id"), getConfig().getString("server-id",""));
            var settings = ReloadConfiguration.settings(getConfig());
            HikariConfig hc = new HikariConfig();
            // DriverManager may already have been initialized by another plugin's classloader.
            // Resolve the bundled driver explicitly through this plugin's Hikari classloader.
            hc.setDriverClassName("org.mariadb.jdbc.Driver");
            hc.setJdbcUrl(getConfig().getString("database.url"));
            hc.setUsername(getConfig().getString("database.username")); hc.setPassword(getConfig().getString("database.password"));
            hc.setMaximumPoolSize(positive("database.pool-size",8)); hc.setMinimumIdle(0);
            hc.setConnectionTimeout(5000); hc.setValidationTimeout(2000); hc.setInitializationFailTimeout(-1);
            hc.setPoolName("TwilightClans");
            HikariDataSource createdDatabase = new HikariDataSource(hc);
            synchronized (lifecycleFence) {
                if (closed.get()) { createdDatabase.close(); throw new CancellationException("Plugin stopped during startup"); }
                database = createdDatabase;
            }
            Schema.initialize(createdDatabase);
            ClanService built = new ClanService(createdDatabase,settings);
            presence = new PresenceService(createdDatabase,nodeId,Duration.ofSeconds(positive("sync.presence-lifetime-seconds",60)));
            cache = new VersionedCache<>(positive("cache.max-clans",2048),work.executor(),id -> {
                Clan c = built.findClan(id).orElse(null);
                return c == null ? new VersionedCache.Snapshot<>(0,true,null)
                        : new VersionedCache.Snapshot<>(c.version(),c.status()!=Clan.Status.ACTIVE,c);
            });
            service = built;
            var defaults = NetworkSync.Config.defaults(getConfig().getString("redis.uri"),getConfig().getString("redis.stream"),nodeId);
            var config = new NetworkSync.Config(defaults.redisUri(),defaults.stream(),nodeId,
                    Duration.ofSeconds(positive("redis.heartbeat-seconds",15)),Duration.ofSeconds(positive("redis.stale-seconds",45)),
                    Duration.ofSeconds(positive("sync.reconcile-seconds",900)),Duration.ofDays(positive("redis.retention-days",7)),
                    positive("redis.batch-size",defaults.batchSize()),getConfig().getLong("redis.max-stream-entries",defaults.maxStreamEntries()),
                    positive("redis.socket-timeout-millis",defaults.socketTimeoutMillis()));
            NetworkSync createdNetwork = new NetworkSync(createdDatabase,config,getDataFolder().toPath().resolve("stream-cursor"),this::invalidate,this::reconcile,this::trace);
            synchronized (lifecycleFence) {
                if (closed.get()) { createdNetwork.close(); throw new CancellationException("Plugin stopped during startup"); }
                network = createdNetwork;
                createdNetwork.start();
            }
        } catch (Exception | LinkageError e) { service=null;closeNetwork();closeDatabase();throw new CompletionException(e); }
    }

    private void closeNetwork() {
        NetworkSync current;
        synchronized (lifecycleFence) {
            current=network;
            if (current==null || networkClosed) return;
            networkClosed=true;
        }
        if (current!=null) current.close();
    }

    private void closeDatabase() {
        HikariDataSource current;
        synchronized (lifecycleFence) {
            current=database;
            if (current==null || databaseClosed) return;
            databaseClosed=true;
        }
        if (current!=null) current.close();
    }

    private void startPaper() {
        if (closed.get()) return;
        combat=new CombatGuard(this);
        var pointsPlugin=Bukkit.getPluginManager().getPlugin("PlayerPoints");
        if(!(pointsPlugin instanceof org.black_ixx.playerpoints.PlayerPoints playerPoints)||!playerPoints.isEnabled())
            throw new IllegalStateException("PlayerPoints is required");
        points=playerPoints.getAPI();
        regions=new ClanRegions(this);
        Bukkit.getPluginManager().registerEvents(regions,this);
        if (getConfig().getBoolean("integrations.huskhomes.enabled",true) && Bukkit.getPluginManager().isPluginEnabled("HuskHomes")) {
            try { homes = new HuskHomesBridge(this,128,getConfig().getBoolean("integrations.huskhomes.require-cross-server",true),this::mayCompleteHomeTeleport);
                homes.networkStatus().thenAccept(status->{homeNetwork=status;if(!status.configuredForNetwork())getLogger().warning("HuskHomes cross-server configuration incomplete: "+status);}); }
            catch (LinkageError | RuntimeException error) { getLogger().warning("HuskHomes integration unavailable: " + error); }
        }
        api = new DefaultClansApi(id -> work.submit(() -> service.findClan(id).map(this::publicView)),
                id -> work.submit(() -> service.findPlayerClan(id).map(this::publicView)));
        Bukkit.getServicesManager().register(ClansApi.class,api,this,ServicePriority.Normal);
        if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) new ClanExpansion(this).register();
        started=true;
        Bukkit.getOnlinePlayers().forEach(this::join);
        maintenanceTasks.addAll(scheduleMaintenance(getConfig()));
        regions.start();
        refreshTop();
        getLogger().info("TwilightClans ready, node=" + nodeId);
    }

    public ClanService service() { if (service == null) throw new ClanException("NOT_READY"); return service; }
    public AsyncWork work() { return work; }
    public Texts texts() { return texts; }
    public ClanMenus menus() { return menus; }
    public String nodeId() { return nodeId; }
    public ClanRegions regions() { return regions; }
    public HuskHomesBridge homes() { return homes; }
    public boolean pointsEnabled(){return points!=null;}
    public void requireTeleportAllowed(UUID player){if(combat!=null)combat.requireAllowed(player);}
    public boolean ready() { return service != null && started && !closed.get(); }
    public boolean acceptingActions(){return ready()&&!reloadPending;}
    public boolean reloading(){return reloadPending;}
    @Override public FileConfiguration getConfig(){FileConfiguration current=runtimeConfig;return current==null?super.getConfig():current;}
    public boolean trusted() { return ready() && network != null && network.trusted(); }
    private boolean mayCompleteHomeTeleport(UUID player,UUID clanId,HuskHomesBridge.HomePosition destination) {
        Player current=Bukkit.getPlayer(player);
        if(!trusted()||!membershipVerified(player)||current==null||!current.hasPermission("twilight.clans.use")
                ||!current.hasPermission("twilight.clans.home")||combat!=null&&!combat.allowed(player))return false;
        return cached(player).filter(clan->clan.id().equals(clanId)&&clan.status()==Clan.Status.ACTIVE&&ClanHomePolicy.valid(clan.integrations()))
                .map(clan->{
                    String encoded=clan.integrations().get("home.position");
                    if(encoded==null)return false;
                    try{return destination.equals(json.fromJson(encoded,HuskHomesBridge.HomePosition.class));}
                    catch(RuntimeException invalid){return false;}
                }).orElse(false);
    }
    public List<Clan> leaderboard() { return leaderboard; }
    public String diagnostic() { return "node="+nodeId+" backlog="+work.backlog()+" sync="+(network==null?"starting":network.health())+" huskhomesConfig="+homeNetwork+" playerpoints="+pointsEnabled()+" regions="+(regions==null?"starting":regions.diagnostic()); }

    public Optional<Clan> cached(UUID player) {
        UUID id = membership.get(player);
        if (id == null || cache == null) return Optional.empty();
        return cache.peek(id).filter(v -> v.verified() && !v.snapshot().deleted()).map(v -> v.snapshot().value());
    }
    public boolean membershipVerified(UUID player) {
        if (!known.contains(player)) return false;
        return !membership.containsKey(player) || cached(player).isPresent();
    }
    public CompletableFuture<Optional<Clan>> refreshPlayer(UUID player) {
        if (!ready()) return CompletableFuture.failedFuture(new ClanException("NOT_READY"));
        CompletableFuture<Optional<Clan>> result = new CompletableFuture<>();
        CompletableFuture<Optional<Clan>> existing = playerLoads.putIfAbsent(player,result);
        if (existing != null) return existing;
        readPlayer(player,result,3);
        return result;
    }

    private void readPlayer(UUID player,CompletableFuture<Optional<Clan>> result,int retries) {
        long epoch;
        synchronized(membershipFence) { epoch=playerEpochs.computeIfAbsent(player,ignored->new AtomicLong()).get(); }
        work.submit(() -> service.findPlayerClan(player)).whenComplete((found,error) -> {
            if(error!=null) { finishPlayerRead(player,result,null,error); return; }
            Optional<Clan> accepted=Optional.empty(); boolean stale=false;
            synchronized(membershipFence) {
                if(!active.contains(player)||!ready()) { playerLoads.remove(player,result); result.complete(Optional.empty()); return; }
                if(playerEpochs.get(player).get()!=epoch) stale=true;
                else if(found.isEmpty()) { membership.remove(player); known.add(player); }
                else {
                    Clan candidate=found.orElseThrow();
                    cache.accept(candidate.id(),new VersionedCache.Snapshot<>(candidate.version(),candidate.status()!=Clan.Status.ACTIVE,candidate));
                    var view=cache.peek(candidate.id()).orElse(null);
                    if(view==null||!view.verified()||view.snapshot().deleted()||!view.snapshot().value().members().containsKey(player)) stale=true;
                    else {
                        Clan current=view.snapshot().value(); membership.put(player,current.id()); known.add(player); accepted=Optional.of(current);
                    }
                }
            }
            if(stale&&retries>0) { readPlayer(player,result,retries-1); return; }
            if(stale) { finishPlayerRead(player,result,null,new VersionedCache.StaleReadException()); return; }
            accepted.ifPresent(clan->{if(regions!=null)regions.accept(clan);});
            finishPlayerRead(player,result,accepted,null);
        });
    }

    private void finishPlayerRead(UUID player,CompletableFuture<Optional<Clan>> result,Optional<Clan> value,Throwable error) {
        playerLoads.remove(player,result);
        if(error==null)result.complete(value);else result.completeExceptionally(error);
    }
    public void join(Player player) {
        UUID id=player.getUniqueId();long epoch;
        synchronized(sessionFence){active.add(id);known.remove(id);supersededSessions.remove(id);epoch=sessionEpochs.computeIfAbsent(id,ignored->new AtomicLong()).incrementAndGet();}
        if(ready())registerPresence(id,player.getName(),epoch,false);
    }
    private void registerPresence(UUID id,String name,long epoch,boolean recovery){
        if(!ready()||joiningSessions.putIfAbsent(id,epoch)!=null)return;
        work.submit(()->{
            try{
                if(!active.contains(id)||sessionEpochs.get(id).get()!=epoch)return false;
                var registered=recovery?presence.recover(id,name):Optional.of(presence.join(id,name));
                if(registered.isEmpty())return false;
                var session=registered.orElseThrow();boolean accepted;
                synchronized(sessionFence){
                    accepted=ready()&&active.contains(id)&&sessionEpochs.get(id).get()==epoch&&(recovery||!supersededSessions.contains(id));
                    if(accepted){sessions.put(id,session);supersededSessions.remove(id);}
                }
                if(!accepted){presence.quit(session);return false;}
                return true;
            }catch(Exception error){throw new CompletionException(error);}
        }).thenCompose(accepted->accepted?refreshPlayer(id).thenApply(ignored->null):CompletableFuture.completedFuture(null))
                .whenComplete((ignored,error)->{
                    joiningSessions.remove(id,epoch);if(error!=null)trace("Presence registration failed: player="+id+" error="+rootCause(error));
                    if(active.contains(id)&&sessionEpochs.get(id).get()!=epoch)main(()->{Player current=Bukkit.getPlayer(id);if(current!=null)registerPresence(id,current.getName(),sessionEpochs.get(id).get(),false);});
                });
    }
    public void quit(UUID player) {
        PresenceService.Session session;
        synchronized(sessionFence){
            active.remove(player);known.remove(player);membership.remove(player);supersededSessions.remove(player);
            sessionEpochs.computeIfAbsent(player,ignored->new AtomicLong()).incrementAndGet();session=sessions.remove(player);
        }
        if(diagnostics!=null)diagnostics.quit(player);
        playerEpochs.computeIfAbsent(player,ignored -> new AtomicLong()).incrementAndGet();
        if(session!=null&&ready())work.submit(()->{try{presence.quit(session);}catch(Exception error){throw new CompletionException(error);}return null;});
        flushHarvest();
    }
    private CompletionStage<Void> reconcile() {
        if (cache != null) cache.invalidateAll(); known.clear();
        CompletableFuture<Void> players=refreshPlayers(List.copyOf(active)).toCompletableFuture();
        CompletableFuture<Void> hosted=regions==null?CompletableFuture.completedFuture(null):regions.reconcile();
        return CompletableFuture.allOf(players,hosted);
    }
    private CompletionStage<Void> refreshPlayers(List<UUID> players) {
        CompletableFuture<Void> chain=CompletableFuture.completedFuture(null);
        int batch=Math.max(1,getConfig().getInt("workers.threads",4));
        for(int from=0;from<players.size();from+=batch){
            List<UUID> group=List.copyOf(players.subList(from,Math.min(players.size(),from+batch)));
            chain=chain.thenCompose(unused->CompletableFuture.allOf(group.stream().map(this::refreshPlayer).toArray(CompletableFuture[]::new)));
        }
        return chain;
    }
    private void invalidate(ChangeEvent event) {
        if (cache == null || event.clanId()==null) return;
        if(regions!=null)regions.refresh(event.clanId());
        boolean used; Set<UUID> membershipChecks=Set.of();
        synchronized(membershipFence) {
            var previous=cache.peek(event.clanId()).orElse(null);
            if(previous!=null&&previous.snapshot().version()>=event.clanVersion()
                    &&(!event.type().equals("DELETED")||previous.snapshot().deleted()))return;
            used=membership.containsValue(event.clanId());
            cache.invalidate(event.clanId(),event.clanVersion(),event.type().equals("DELETED"));
            for(var entry:membership.entrySet())if(entry.getValue().equals(event.clanId())) {
                known.remove(entry.getKey());playerEpochs.computeIfAbsent(entry.getKey(),ignored->new AtomicLong()).incrementAndGet();
            }
            if(event.type().equals("DELETED")) {
                cache.accept(event.clanId(),new VersionedCache.Snapshot<>(event.clanVersion(),true,null));
                membershipChecks=applyClanToMembers(event.clanId());
            }
        }
        membershipChecks.forEach(player->refreshPlayer(player).exceptionally(error->Optional.empty()));
        if((used||event.clanVersion()==1&&!active.isEmpty())&&!event.type().equals("DELETED"))refreshClan(event.clanId(),3);
    }
    public void changed(Clan c) {
        if(c!=null&&regions!=null)regions.accept(c);
        if(network!=null)network.wakePublisher();
        if(c==null || cache==null)return;
        Set<UUID> membershipChecks;
        synchronized(membershipFence) {
            if(!cache.accept(c.id(),new VersionedCache.Snapshot<>(c.version(),c.status()!=Clan.Status.ACTIVE,c)))return;
            membershipChecks=applyClanToMembers(c.id());
        }
        membershipChecks.forEach(player->refreshPlayer(player).exceptionally(error->Optional.empty()));
    }

    /** One clan read per event burst; membership queries are needed only for changed membership. */
    private void refreshClan(UUID id,int retries) {
        if(!ready())return;
        CompletableFuture<Void> result=new CompletableFuture<>();
        if(clanLoads.putIfAbsent(id,result)!=null)return;
        cache.refresh(id).whenComplete((snapshot,error)-> {
            Set<UUID> membershipChecks=Set.of(); boolean stale;
            synchronized(membershipFence) {
                if(error==null)membershipChecks=applyClanToMembers(id);
                clanLoads.remove(id,result);
                stale=membership.containsValue(id)&&cache.peek(id).map(view->!view.verified()).orElse(false);
            }
            membershipChecks.forEach(player->refreshPlayer(player).exceptionally(failure->Optional.empty()));
            if(error==null)result.complete(null);else result.completeExceptionally(error);
            if(stale&&retries>0&&(error==null||rootCause(error) instanceof VersionedCache.StaleReadException))refreshClan(id,retries-1);
        });
    }

    /** Called under membershipFence. A clan snapshot never overwrites a different clan's pointer. */
    private Set<UUID> applyClanToMembers(UUID id) {
        var view=cache.peek(id).orElse(null);
        if(view==null||!view.verified())return Set.of();
        Clan current=view.snapshot().deleted()?null:view.snapshot().value();
        Set<UUID> affected=new HashSet<>(), checks=new HashSet<>();
        membership.forEach((player,clan)->{if(clan.equals(id))affected.add(player);});
        if(current!=null)affected.addAll(current.members().keySet());
        for(UUID player:affected) {
            if(!active.contains(player))continue;
            playerEpochs.computeIfAbsent(player,ignored->new AtomicLong()).incrementAndGet();
            boolean stays=current!=null&&current.members().containsKey(player)&&id.equals(membership.get(player));
            if(stays)known.add(player);
            else {known.remove(player);checks.add(player);}
        }
        if(current!=null&&regions!=null)regions.accept(current);
        return checks;
    }
    private void presenceTick() {
        if (!ready() || !presenceRunning.compareAndSet(false,true)) return;
        work.submit(() -> {
            try {
                var snapshot=List.copyOf(sessions.values());Map<UUID,PresenceService.Session> expected=new HashMap<>();snapshot.forEach(session->expected.put(session.playerId(),session));
                for(UUID old:presence.heartbeat(snapshot))synchronized(sessionFence){
                    if(sessions.remove(old,expected.get(old))){known.remove(old);supersededSessions.add(old);}
                }
            }
            catch (Exception e) { known.clear(); if(network!=null)network.invalidateTrust("Presence SQL unavailable"); }
            return null;
        }).whenComplete((v,e)->presenceRunning.set(false));
        for(UUID id:active.stream().filter(player->!sessions.containsKey(player)).limit(32).toList()){
            Player player=Bukkit.getPlayer(id);if(player!=null)registerPresence(id,player.getName(),sessionEpochs.computeIfAbsent(id,ignored->new AtomicLong()).get(),true);
        }
        refreshPlayers(active.stream().filter(id->!membershipVerified(id)).limit(32).toList()).exceptionally(error->null);
    }

    private void deliverPlayerNotices() {
        if(!acceptingActions() || sessions.isEmpty() || !readingNotices.compareAndSet(false,true))return;
        work.submit(()->service.takePlayerNotices(nodeId)).whenComplete((notices,failure)->main(()->{
            try {
                if(failure!=null){
                    trace("Player notice fetch failed: "+rootCause(failure).getClass().getSimpleName());
                    return;
                }
                for(ClanService.PlayerNotice notice:notices){
                    PresenceService.Session current=sessions.get(notice.player());
                    if(current==null || !current.sessionId().equals(notice.session()))continue;
                    Player player=Bukkit.getPlayer(notice.player());
                    if(player==null || !player.isOnline())continue;
                    Component actor=Component.text(notice.actor());
                    texts.send(player,notice.messageKey(),Map.of("clan",Component.text(notice.clan()),"player",actor,"actor",actor));
                }
            } finally {
                readingNotices.set(false);
            }
        }));
    }
    public void harvest(UUID clan) { if(acceptingActions())harvest.computeIfAbsent(clan,id->new AtomicLong()).incrementAndGet(); }
    public void flushHarvest() {
        if (!ready() || !flushing.compareAndSet(false,true)) return;
        Map<UUID,Long> batch=new HashMap<>(); harvest.forEach((id,count)-> { long n=count.getAndSet(0); if(n>0)batch.put(id,n); });
        Map<UUID,UUID> ids=new HashMap<>(); batch.keySet().forEach(id->ids.put(id,UUID.randomUUID()));
        work.submit(() -> {
            for(var e:batch.entrySet()) {
                try { changed(service.addHarvest(ids.get(e.getKey()),e.getKey(),e.getValue()).clan()); }
                catch(ClanException error) {
                    // Keep the original batch identity when the SQL commit outcome may be uncertain.
                    if (!error.code().equals("CLAN_NOT_ACTIVE")) pendingHarvest.put(ids.get(e.getKey()),Map.entry(e.getKey(),e.getValue()));
                }
            }
            retryHarvest(); return null;
        }).whenComplete((v,error)-> { if(error!=null) batch.forEach((id,n)->pendingHarvest.putIfAbsent(ids.get(id),Map.entry(id,n))); flushing.set(false); });
    }
    private final Map<UUID,Map.Entry<UUID,Long>> pendingHarvest=new ConcurrentHashMap<>();
    private void retryHarvest() {
        for(var e:List.copyOf(pendingHarvest.entrySet())) try {
            changed(service.addHarvest(e.getKey(),e.getValue().getKey(),e.getValue().getValue()).clan()); pendingHarvest.remove(e.getKey());
        } catch(ClanException error) { if(error.code().equals("CLAN_NOT_ACTIVE"))pendingHarvest.remove(e.getKey()); }
    }
    private void refreshTop() { if(ready())work.submit(()->service.top(100)).thenAccept(top->leaderboard=top); }
    private int successionOffset;
    private final AtomicBoolean successionRunning=new AtomicBoolean();
    private void successionTick() {
        if(!acceptingActions()||!successionRunning.compareAndSet(false,true))return;
        successionOffset=0;successionBatch();
    }
    private void successionBatch(){
        work.submit(()->{var ids=service.activeClanIds(successionOffset,100);
            for(UUID id:ids)try{var result=service.succession(UUID.randomUUID(),id);if(result.code().equals("OK"))changed(result.clan());}catch(ClanException ignored){}
            return ids.size();
        }).whenComplete((count,error)->{
            if(error!=null||count<100||!ready()){successionRunning.set(false);return;}
            successionOffset+=count;main(()->Bukkit.getScheduler().runTaskLater(this,this::successionBatch,20L));
        });
    }
    public <T> void action(UUID player,Supplier<T> body,java.util.function.Consumer<T> success) {
        if(!acceptingActions()){send(player,"loading");return;}
        actionsInFlight.incrementAndGet();
        work.submit(body).whenComplete((value,error)->main(()-> {
            try{if(error!=null)failure(player,error); else { success.accept(value); refreshPlayer(player).exceptionally(e->Optional.empty()); }}
            finally{actionsInFlight.decrementAndGet();}
        }));
    }

    public void debug(org.bukkit.command.CommandSender sender,String[] args){
        if(diagnostics!=null)diagnostics.command(sender,args);
    }
    public void trace(String message){if(diagnostics!=null)diagnostics.event(message);}
    /** Standard PlayerPoints only. Warm its synchronous balance cache on a worker before firing its event on Paper. */
    public <T> void paidAction(UUID player,int cost,Supplier<T> body,java.util.function.Consumer<T> success){
        if(!Bukkit.isPrimaryThread()){main(()->paidAction(player,cost,body,success));return;}
        if(!acceptingActions()){send(player,"loading");return;}
        if(points==null){send(player,"payment-unavailable");return;}
        if(cost<1)throw new IllegalArgumentException("Payment must be positive");
        if(!purchases.add(player)){send(player,"payment-busy");return;}
        try{
            work.submit(()->points.look(player)).whenComplete((balance,error)->main(()->{
                if(error!=null){purchases.remove(player);send(player,"payment-unavailable");trace("PlayerPoints balance lookup failed: "+rootCause(error));return;}
                chargeAndRun(player,cost,body,success);
            }));
        }catch(RejectedExecutionException busy){purchases.remove(player);send(player,"busy");}
    }
    private <T> void chargeAndRun(UUID player,int cost,Supplier<T> body,java.util.function.Consumer<T> success){
        try{if(!points.take(player,cost)){purchases.remove(player);send(player,"payment-insufficient");return;}}
        catch(RuntimeException error){purchases.remove(player);send(player,"payment-unavailable");trace("PlayerPoints debit failed: "+error);return;}
        chargedPurchases.put(player,cost);
        CompletableFuture<T> result;
        try{result=work.submit(body);}catch(RejectedExecutionException busy){refund(player,cost);chargedPurchases.remove(player);purchases.remove(player);send(player,"busy");return;}
        result.whenComplete((value,error)->{
            if(closed.get()||!isEnabled()){
                if(error!=null)getLogger().warning("PlayerPoints purchase ended during shutdown; inspect before refunding: player="+player+" amount="+cost+" error="+rootCause(error).getClass().getSimpleName());
                chargedPurchases.remove(player);purchases.remove(player);return;
            }
            main(()->{
            try{
                if(error!=null){
                    Throwable reason=rootCause(error);
                    boolean definite=reason instanceof RejectedExecutionException||reason instanceof IllegalArgumentException||reason instanceof ArithmeticException
                            ||reason instanceof ClanException ce&&!Set.of("DATABASE_UNAVAILABLE","DATABASE_COMMIT_UNKNOWN").contains(ce.code());
                    if(definite){refund(player,cost);failure(player,error);}
                    else{getLogger().warning("Unconfirmed PlayerPoints purchase: player="+player+" amount="+cost);trace("Purchase requires inspection: "+reason);send(player,"payment-uncertain");}
                    return;
                }
                try{success.accept(value);}catch(RuntimeException notice){trace("Committed action notification failed: "+rootCause(notice));}
                refreshPlayer(player).exceptionally(ignored->Optional.empty());
            }finally{chargedPurchases.remove(player);purchases.remove(player);}
            });
        });
    }
    private void refund(UUID player,int cost){
        try{if(!points.give(player,cost))throw new IllegalStateException("PlayerPoints refused refund");}
        catch(RuntimeException failure){getLogger().severe("PlayerPoints refund needs staff attention: player="+player+" amount="+cost);trace("Refund failed: "+failure.getClass().getSimpleName());}
    }

    public void failure(UUID player,Throwable error) {
        Throwable cause=rootCause(error);
        if(cause instanceof RejectedExecutionException){send(player,"busy");return;}
        String code=failureCode(cause);
        if(code.equals("DATABASE_UNAVAILABLE")){if(network!=null)network.invalidateTrust("SQL operation failed");if(cache!=null)cache.invalidateAll();known.clear();}
        trace("Player action failed: player="+player+" code="+code+" cause="+cause);
        main(() -> {
            Player recipient = Bukkit.getPlayer(player);
            if (recipient != null) texts.sendError(recipient, "error", code);
        });
    }

    public static String failureCode(Throwable error) {
        Throwable cause = rootCause(error);
        if (cause instanceof ClanException failure) return failure.code();
        if (cause instanceof RejectedExecutionException) return "OPERATION_PENDING";
        if (cause instanceof IllegalArgumentException || cause instanceof ArithmeticException) return "INVALID_INPUT";
        if (cause instanceof java.sql.SQLException) return "DATABASE_UNAVAILABLE";
        return "OPERATION_FAILED";
    }
    public void send(UUID player,String message){send(player,message,Map.of());}
    public void send(UUID player,String message,Map<String,Component> vars){
        main(()-> {Player p=Bukkit.getPlayer(player);if(p!=null)texts.send(p,message,vars);});
    }
    public void main(Runnable body){if(!closed.get()&&isEnabled()){if(Bukkit.isPrimaryThread())body.run();else Bukkit.getScheduler().runTask(this,body);}}
    private BukkitTask timer(Runnable body,long seconds){return Bukkit.getScheduler().runTaskTimer(this,body,20L+(long)(Math.random()*20),Math.multiplyExact(seconds,20L));}
    private List<BukkitTask> scheduleMaintenance(FileConfiguration config){
        List<BukkitTask> tasks=new ArrayList<>();
        try{
            tasks.add(timer(this::presenceTick,config.getInt("sync.presence-seconds",15)));
            tasks.add(timer(this::deliverPlayerNotices,1));
            tasks.add(timer(this::flushHarvest,config.getInt("sync.harvest-flush-seconds",900)));
            tasks.add(timer(this::refreshTop,30));
            tasks.add(timer(this::successionTick,config.getInt("sync.inactivity-check-seconds",3600)));
            return tasks;
        }catch(RuntimeException failure){tasks.forEach(BukkitTask::cancel);throw failure;}
    }

    private record ReloadFiles(YamlConfiguration config,YamlConfiguration menus){}
    /** Stage files off-thread; publish only on Paper after all old paid/action/harvest work has settled. */
    public void reload(CommandSender sender){
        if(!Bukkit.isPrimaryThread()){main(()->reload(sender));return;}
        if(!(sender instanceof ConsoleCommandSender)&&!sender.hasPermission("twilight.clans.reload")){texts.send(sender,"no-permission");return;}
        if(reloadPending){texts.send(sender,"reload-busy");return;}
        if(!ready()){texts.send(sender,"loading");return;}
        reloadPending=true;
        texts.send(sender,"reload-started");
        work.submit(()->{
            try{return new ReloadFiles(ReloadConfiguration.load(this),ClanMenus.loadConfiguration(this));}
            catch(Exception failure){throw new CompletionException(failure);}
        })
                .whenComplete((files,error)->main(()->{
                    if(error!=null){reloadFailed(sender,error);return;}
                    ClanMenus candidate=null;
                    try{
                        var style=ReloadConfiguration.validate(this,files.config());
                        ClanSettings settings=ReloadConfiguration.settings(files.config());
                        candidate=ClanMenus.prepare(this,files.menus());
                        ClanMenus validated=candidate;
                        flushHarvest();
                        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
                        new BukkitRunnable(){
                            private int ticks;
                            @Override public void run(){
                                if(closed.get()||!isEnabled()){cancel();validated.close();return;}
                                if(actionsInFlight.get()==0&&purchases.isEmpty()&&!flushing.get()&&pendingHarvest.isEmpty()
                                        &&!successionRunning.get()&&work.idle()){
                                    cancel();applyReload(sender,files.config(),settings,style,validated);return;
                                }
                                if(System.nanoTime()>=deadline){cancel();validated.close();reloadFailed(sender,new IllegalStateException("Active operations did not settle within 30 seconds"));return;}
                                if(++ticks%20==0&&!flushing.get())flushHarvest();
                            }
                        }.runTaskTimer(this,1L,1L);
                    }catch(RuntimeException failure){if(candidate!=null)candidate.close();reloadFailed(sender,failure);}
                }));
    }
    private void applyReload(CommandSender sender,FileConfiguration next,ClanSettings settings,
                             com.twilight.claims.api.BoundaryStyle style,ClanMenus candidate){
        List<BukkitTask> timers=List.of();
        BukkitTask regionRecovery=null;
        ClanService nextService;
        Texts nextTexts;
        try{
            nextService=new ClanService(database,settings);
            nextTexts=new Texts(next);
            timers=scheduleMaintenance(next);
            regionRecovery=regions.prepareReload(next.getLong("sync.claim-recovery-seconds",15));
            candidate.activate();
        }catch(RuntimeException failure){timers.forEach(BukkitTask::cancel);if(regionRecovery!=null)regionRecovery.cancel();candidate.close();reloadFailed(sender,failure);return;}
        ClanMenus previous=menus;
        runtimeConfig=next;
        texts=nextTexts;
        service=nextService;
        menus=candidate;
        maintenanceTasks.forEach(BukkitTask::cancel);maintenanceTasks.clear();maintenanceTasks.addAll(timers);
        commands.clearConfirmations();
        previous.close();
        diagnostics.reload(next.getBoolean("debug.enabled",false));
        reloadPending=false;
        regions.reload(style,regionRecovery);
        refreshTop();
        texts.send(sender,"reload-success");
        trace("Configuration, messages and menus reloaded");
    }
    private void reloadFailed(CommandSender sender,Throwable error){
        reloadPending=false;
        Throwable cause=rootCause(error);
        if(cause instanceof ReloadConfiguration.RestartRequiredException restart){
            texts.send(sender,"reload-restart-required",Map.of("keys",Component.text(String.join(", ",restart.keys()))));
        }else{
            // YAML parser messages may contain literal configuration values. Keep secrets out of chat/log output.
            texts.send(sender,"reload-failed",Map.of("reason",Component.text(cause.getClass().getSimpleName())));
            getLogger().warning("Reload rejected; previous settings remain active ("+cause.getClass().getSimpleName()+")");
        }
    }
    private int positive(String key,int fallback){int n=getConfig().getInt(key,fallback);if(n<1)throw new IllegalArgumentException(key+" must be positive");return n;}
    public static Throwable rootCause(Throwable error){while((error instanceof CompletionException||error instanceof ExecutionException)&&error.getCause()!=null)error=error.getCause();return error;}
    private ClansApi.ClanView publicView(Clan c){
        Map<UUID,ClansApi.Member> members=new HashMap<>(); c.members().forEach((id,m)->members.put(id,new ClansApi.Member(id,m.name(),m.role(),m.joinedAt(),m.lastSeen())));
        Map<String,ClansApi.Role> roles=new HashMap<>();c.roles().forEach((id,r)->roles.put(id,new ClansApi.Role(id,r.name(),r.priority(),r.permissions().stream().map(Enum::name).collect(java.util.stream.Collectors.toSet()),r.owner())));
        return new ClansApi.ClanView(c.id(),c.name(),c.tag(),c.owner(),c.version(),c.status().name(),c.xp(),c.areaLimit(),members,roles);
    }
    @Override public void onDisable(){
        if(closed.getAndSet(true))return;
        chargedPurchases.forEach((player,cost)->getLogger().warning("Pending PlayerPoints action at shutdown; verify its clan result before refunding: player="+player+" amount="+cost));
        if(diagnostics!=null)diagnostics.close();
        if(menus!=null)menus.close();
        Bukkit.getServicesManager().unregisterAll(this); if(api!=null)api.close();
        if(regions!=null)regions.close();if(homes!=null)homes.close();
        closeNetwork();
        if(work!=null){
            work.close();
            Thread finalizer=new Thread(()->{
                try {
                    if(!work.await(30)){getLogger().warning("SQL workers still running at shutdown; unresolved operations remain recoverable in MariaDB");return;}
                    closeNetwork();
                    if(service!=null){
                        retryHarvest();
                        for(var e:harvest.entrySet()){
                            long count=e.getValue().getAndSet(0);
                            if(count>0)try{service.addHarvest(UUID.randomUUID(),e.getKey(),count);}catch(RuntimeException error){getLogger().warning("Unsaved harvest at shutdown: "+error.getMessage());}
                        }
                        for(var s:sessions.values())try{presence.quit(s);}catch(Exception ignored){}
                    }
                }catch(InterruptedException error){Thread.currentThread().interrupt();}
                finally{closeDatabase();}
            },"TwilightClans-shutdown");
            finalizer.setDaemon(true);finalizer.start();
        }
    }
}
