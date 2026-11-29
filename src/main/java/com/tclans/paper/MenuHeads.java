package com.tclans.paper;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.tclans.TwilightClans;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Main-thread cache; unresolved player textures are fetched on a bounded worker pool. */
final class MenuHeads implements AutoCloseable {
    private static final int MAX_CACHE=1024,MAX_LOOKUPS=8;
    private static final long SUCCESS_TTL=TimeUnit.MINUTES.toNanos(15),FAILURE_TTL=TimeUnit.SECONDS.toNanos(30);
    // Shared by menu generations: reload cannot multiply pending network requests or the request rate.
    private static final Semaphore LOOKUPS=new Semaphore(MAX_LOOKUPS);
    private static long requestWindow;
    private static int requestStarts;
    private final TwilightClans plugin;
    private final LinkedHashMap<String,Entry> cache=new LinkedHashMap<>(16,.75f,true);
    private final ThreadPoolExecutor resolver=new ThreadPoolExecutor(2,2,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(MAX_LOOKUPS),task->{
                Thread thread=new Thread(task,"TwilightClans-skin-resolver");
                thread.setDaemon(true);return thread;
            },new ThreadPoolExecutor.AbortPolicy());
    private volatile boolean open=true;

    private static final class Entry {
        private ItemStack item;
        private long expiresAt;
        private CompletableFuture<PlayerProfile> loading;
        private Entry(ItemStack item,long expiresAt){this.item=item;this.expiresAt=expiresAt;}
    }

    MenuHeads(TwilightClans plugin){this.plugin=plugin;}

    /** Returns a fresh icon immediately. Until a skin is available the fallback has no unresolved profile. */
    ItemStack head(UUID id,String name){
        if(!Bukkit.isPrimaryThread())throw new IllegalStateException("Menu heads require the server thread");
        if(!open)return plain();
        if(name!=null&&!name.matches("[A-Za-z0-9_]{1,16}"))name=null;
        if(id==null&&name==null)return plain();
        String key=id==null?"name:"+name.toLowerCase(Locale.ROOT):"uuid:"+id;
        long now=System.nanoTime();
        try{
            Player online=id==null?Bukkit.getPlayerExact(name):Bukkit.getPlayer(id);
            if(online!=null){
                PlayerProfile profile=online.getPlayerProfile();
                if(hasSkin(profile)){
                    ItemStack item=icon(profile);
                    remember(key,item,now+SUCCESS_TTL);
                    return item.clone();
                }
            }
        }catch(RuntimeException invalid){/* An unavailable live profile must not break the menu. */}
        Entry entry=cache.get(key);
        if(entry!=null&&(entry.loading!=null||now<entry.expiresAt))return copy(entry.item);
        // UUID is authoritative for clan members; an old reused name must not substitute a different player.
        PlayerProfile seed;
        try{
            seed=Bukkit.createProfileExact(id,id==null?name:null);
            seed.completeFromCache(); // Explicitly cache-only: this never performs an outgoing lookup.
            if(hasSkin(seed)){
                ItemStack item=icon(seed);
                remember(key,item,now+SUCCESS_TTL);
                return item.clone();
            }
        }catch(RuntimeException unavailable){
            ItemStack fallback=entry==null?null:entry.item;
            remember(key,fallback,now+FAILURE_TTL);
            return copy(fallback);
        }
        if(entry==null){entry=new Entry(null,0);cache.put(key,entry);trim();}
        if(tryLookup(now)){
            Entry expected=entry;
            try{
                CompletableFuture<PlayerProfile> future=CompletableFuture.supplyAsync(()->{
                    // Force the official texture lookup even when the backend uses offline authentication.
                    // A UUID-only profile may gain a skin while complete() still returns false (no name).
                    if(open)seed.complete(true,true);
                    return seed;
                },resolver);
                expected.loading=future;
                future.whenComplete((profile,failure)->{
                    // Release on actual API completion, even after this menu generation has been retired.
                    LOOKUPS.release();
                    if(!open)return;
                    plugin.main(()->{
                        if(!open||cache.get(key)!=expected)return;
                        expected.loading=null;
                        try{
                            if(failure==null&&hasSkin(profile)){
                                expected.item=icon(profile);expected.expiresAt=System.nanoTime()+SUCCESS_TTL;
                            }else expected.expiresAt=System.nanoTime()+FAILURE_TTL;
                        }catch(RuntimeException invalid){expected.expiresAt=System.nanoTime()+FAILURE_TTL;}
                        trim();
                    });
                });
            }catch(RuntimeException failure){
                LOOKUPS.release();expected.loading=null;expected.expiresAt=now+FAILURE_TTL;
            }
        }
        return copy(entry.item);
    }

    private static synchronized boolean tryLookup(long now){
        if(requestWindow==0||now-requestWindow>=TimeUnit.SECONDS.toNanos(1)){requestWindow=now;requestStarts=0;}
        if(requestStarts>=MAX_LOOKUPS||!LOOKUPS.tryAcquire())return false;
        requestStarts++;return true;
    }
    private void remember(String key,ItemStack item,long expiresAt){
        Entry existing=cache.get(key);
        if(existing==null)cache.put(key,new Entry(item,expiresAt));
        else{existing.item=item;existing.expiresAt=expiresAt;}
        trim();
    }
    private void trim(){
        if(cache.size()<=MAX_CACHE)return;
        var entries=cache.entrySet().iterator();
        while(cache.size()>MAX_CACHE&&entries.hasNext())if(entries.next().getValue().loading==null)entries.remove();
    }
    private static boolean hasSkin(PlayerProfile profile){
        try{return profile!=null&&profile.getTextures().getSkin()!=null;}
        catch(RuntimeException invalid){return false;}
    }
    private static ItemStack icon(PlayerProfile profile){
        ItemStack item=plain();SkullMeta meta=(SkullMeta)item.getItemMeta();
        meta.setPlayerProfile(profile.clone());item.setItemMeta(meta);return item;
    }
    private static ItemStack plain(){return new ItemStack(Material.PLAYER_HEAD);}
    private static ItemStack copy(ItemStack item){return item==null?plain():item.clone();}

    @Override public void close(){
        open=false;cache.clear();
        // Accepted tasks must finish so admission is released only after their underlying I/O ends.
        resolver.shutdown();
    }
}
