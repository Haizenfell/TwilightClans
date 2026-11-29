package com.tclans.paper;

import com.tclans.TwilightClans;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.PlayerQuitEvent;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** One private chat response becomes a typed GUI input, never a command. */
public final class ChatPrompts implements Listener,AutoCloseable {
    private record Input(long expires,Consumer<String> response){}
    private final Map<UUID,Input> pending=new ConcurrentHashMap<>();
    private final TwilightClans plugin;
    private final org.bukkit.scheduler.BukkitTask cleanup;
    private volatile boolean open=true;
    public ChatPrompts(TwilightClans plugin){this.plugin=plugin;Bukkit.getPluginManager().registerEvents(this,plugin);cleanup=Bukkit.getScheduler().runTaskTimer(plugin,()->pending.entrySet().removeIf(e->System.nanoTime()>e.getValue().expires),600,600);}
    public void request(Player player,String prompt,Consumer<String> response){
        if(!open||!plugin.acceptingActions())return;
        long seconds=Math.clamp(plugin.getConfig().getLong("messages.input-seconds",30),1,300);
        pending.put(player.getUniqueId(),new Input(System.nanoTime()+seconds*1_000_000_000L,response));
        player.closeInventory();player.sendMessage(plugin.texts().notice(prompt));
    }
    @EventHandler(priority=EventPriority.LOWEST) public void chat(AsyncChatEvent event){
        Input input=pending.remove(event.getPlayer().getUniqueId());if(input==null)return;
        event.setCancelled(true);
        if(System.nanoTime()>input.expires)return;
        String value=PlainTextComponentSerializer.plainText().serialize(event.message());
        if(value.length()>128){plugin.send(event.getPlayer().getUniqueId(),"input-too-long");return;}
        if(value.equalsIgnoreCase("cancel"))return;
        plugin.main(()->{if(!open||!plugin.acceptingActions())return;try{input.response.accept(value);}catch(RuntimeException error){plugin.failure(event.getPlayer().getUniqueId(),error);}});
    }
    @EventHandler public void quit(PlayerQuitEvent event){pending.remove(event.getPlayer().getUniqueId());}
    @Override public void close(){open=false;pending.clear();cleanup.cancel();HandlerList.unregisterAll(this);}
}
